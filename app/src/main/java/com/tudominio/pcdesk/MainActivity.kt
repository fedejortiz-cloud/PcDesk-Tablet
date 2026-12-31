package com.tudominio.pcdesk

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.delay
import okhttp3.*
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class ProcInfo(val pid: Int, val name: String, val mem: Double)
data class PcStats(
    val cpu: Double = 0.0,
    val ram: Double = 0.0,
    val ramUsedGb: Double = 0.0,
    val ramTotalGb: Double = 0.0,
    val disk: Double = 0.0,
    val netSpeedMb: Double = 0.0,
    val netTotalMb: Double = 0.0,
    val cpuTempNum: Float = 0f,
    val gpuTempNum: Float = 0f,
    val gpuLoad: String = "--",
    val gpuPower: String = "--",
    val gpuFan: String = "--",
    val procs: List<ProcInfo> = emptyList(),
    val connected: Boolean = false
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableImmersiveMode()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PcDeskThermalApp()
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableImmersiveMode()
    }

    private fun enableImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}

fun parseTemp(str: String): Float {
    val normalized = str.replace(",", ".")
    return Regex("""\d+(\.\d+)?""").find(normalized)?.value?.toFloatOrNull() ?: 0f
}

fun thermalColor(temp: Float, limit: Float, idleColor: Color): Color = when {
    temp <= 0f -> idleColor
    temp >= limit -> Color(0xFFFF3D57)
    temp >= (limit - 12f) -> Color(0xFFFFB300)
    else -> Color(0xFF00E5FF)
}

fun thermalStatus(temp: Float, limit: Float): String = when {
    temp <= 0f -> "SIN SENSOR"
    temp >= limit -> "⚠ ALERTA"
    temp >= (limit - 12f) -> "EN CARGA"
    temp < 48f -> "FRESCO"
    else -> "NORMAL"
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PcDeskThermalApp() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("pcdesk_prefs", Context.MODE_PRIVATE) }

    var host by remember { mutableStateOf(prefs.getString("host", "192.168.1.16:8765") ?: "192.168.1.16:8765") }
    var token by remember { mutableStateOf(prefs.getString("token", "1234") ?: "1234") }
    var alertsEnabled by remember { mutableStateOf(prefs.getBoolean("alerts_enabled", true)) }
    var cpuLimit by remember { mutableStateOf(prefs.getFloat("cpu_limit", 85f)) }
    var gpuLimit by remember { mutableStateOf(prefs.getFloat("gpu_limit", 85f)) }

    var showConfigDialog by remember { mutableStateOf(false) }
    var showAlertDialog by remember { mutableStateOf(false) }
    var lastAlertTimeMs by remember { mutableStateOf(0L) }

    fun savePrefs() {
        prefs.edit()
            .putString("host", host.trim())
            .putString("token", token.trim())
            .putBoolean("alerts_enabled", alertsEnabled)
            .putFloat("cpu_limit", cpuLimit)
            .putFloat("gpu_limit", gpuLimit)
            .apply()
    }

    val toneGen = remember { ToneGenerator(AudioManager.STREAM_ALARM, 100) }
    val httpClient = remember {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    var stats by remember { mutableStateOf(PcStats()) }
    var webSocket by remember { mutableStateOf<WebSocket?>(null) }
    var isConnecting by remember { mutableStateOf(false) }
    var lastNetBytesMb by remember { mutableStateOf(-1.0) }

    var cpuMaxTemp by remember { mutableStateOf(0f) }
    var gpuMaxTemp by remember { mutableStateOf(0f) }

    var cpuTempHist by remember { mutableStateOf(List(30) { 0f }) }
    var gpuTempHist by remember { mutableStateOf(List(30) { 0f }) }

    val pagerState = rememberPagerState(pageCount = { 4 })

    fun playAlertBeep() {
        toneGen.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 600)
    }

    fun connect(forceReconnect: Boolean = false) {
        if (isConnecting && !forceReconnect) return
        val cleanHost = host.trim()
        val cleanToken = token.trim()
        if (cleanHost.isEmpty()) return

        isConnecting = true
        webSocket?.close(1000, "Reconnect")
        val req = Request.Builder().url("ws://$cleanHost/ws?token=$cleanToken").build()
        webSocket = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                isConnecting = false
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
                val cpu = j.optDouble("cpu_percent", 0.0)
                val ram = j.optDouble("ram_percent", 0.0)
                val netSent = j.optDouble("net_sent_mb", 0.0)
                val netRecv = j.optDouble("net_recv_mb", 0.0)
                val totalNet = netSent + netRecv
                val speed = if (lastNetBytesMb >= 0.0) (totalNet - lastNetBytesMb).coerceAtLeast(0.0) else 0.0
                lastNetBytesMb = totalNet

                val cpuT = parseTemp(j.optString("cpu_temp", "--"))
                val gpuT = parseTemp(j.optString("gpu_temp", "--"))

                if (cpuT > cpuMaxTemp) cpuMaxTemp = cpuT
                if (gpuT > gpuMaxTemp) gpuMaxTemp = gpuT

                stats = PcStats(
                    cpu = cpu,
                    ram = ram,
                    ramUsedGb = j.optDouble("ram_used_gb", 0.0),
                    ramTotalGb = j.optDouble("ram_total_gb", 0.0),
                    disk = j.optDouble("disk_percent", 0.0),
                    netSpeedMb = speed,
                    netTotalMb = totalNet,
                    cpuTempNum = cpuT,
                    gpuTempNum = gpuT,
                    gpuLoad = j.optString("gpu_load", "--"),
                    gpuPower = j.optString("gpu_power", "--"),
                    gpuFan = j.optString("gpu_fan", "--"),
                    procs = list,
                    connected = true
                )

                cpuTempHist = cpuTempHist.drop(1) + cpuT
                gpuTempHist = gpuTempHist.drop(1) + gpuT
            }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                isConnecting = false
                stats = stats.copy(connected = false)
            }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                isConnecting = false
                stats = stats.copy(connected = false)
            }
        })
    }

    LaunchedEffect(Unit) {
        while (true) {
            if (!stats.connected && !isConnecting && !showConfigDialog) {
                connect()
            }
            delay(4000)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            webSocket?.close(1000, "App closed")
            toneGen.release()
        }
    }

    LaunchedEffect(stats.cpuTempNum, stats.gpuTempNum, alertsEnabled, cpuLimit, gpuLimit) {
        if (!alertsEnabled) return@LaunchedEffect
        val cpuAlert = stats.cpuTempNum >= cpuLimit && stats.cpuTempNum > 0f
        val gpuAlert = stats.gpuTempNum >= gpuLimit && stats.gpuTempNum > 0f
        if (cpuAlert || gpuAlert) {
            val now = System.currentTimeMillis()
            if (now - lastAlertTimeMs >= 10_000L) {
                lastAlertTimeMs = now
                playAlertBeep()
            }
        }
    }

    fun sendCmd(json: String) { webSocket?.send(json) }

    val bgBrush = Brush.verticalGradient(
        colors = listOf(Color(0xFF090B0F), Color(0xFF040507))
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgBrush)
            .padding(horizontal = 22.dp, vertical = 14.dp)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.weight(1f).fillMaxWidth()
            ) { page ->
                when (page) {
                    0 -> PageThermalFocus(
                        stats = stats,
                        isConnecting = isConnecting,
                        cpuMax = cpuMaxTemp,
                        gpuMax = gpuMaxTemp,
                        cpuLimit = cpuLimit,
                        gpuLimit = gpuLimit,
                        alertsEnabled = alertsEnabled,
                        cpuTempHist = cpuTempHist,
                        gpuTempHist = gpuTempHist,
                        onResetPeaks = {
                            cpuMaxTemp = stats.cpuTempNum
                            gpuMaxTemp = stats.gpuTempNum
                        },
                        onOpenConfig = { showConfigDialog = true },
                        onOpenAlerts = { showAlertDialog = true },
                        sendCmd = ::sendCmd
                    )
                    1 -> PageClockAndMedia(
                        stats = stats,
                        onOpenConfig = { showConfigDialog = true },
                        sendCmd = ::sendCmd
                    )
                    2 -> PageControlDeckPro(::sendCmd)
                    3 -> PageProcessesPro(stats, ::sendCmd)
                }
            }

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                repeat(4) { index ->
                    val active = pagerState.currentPage == index
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 4.dp)
                            .height(6.dp)
                            .width(if (active) 28.dp else 6.dp)
                            .clip(CircleShape)
                            .background(if (active) Color.White else Color(0xFF2D3342))
                    )
                }
            }
        }
    }

    if (showConfigDialog) {
        AlertDialog(
            onDismissRequest = { showConfigDialog = false },
            containerColor = Color(0xFF14171F),
            title = { Text("Conexión con PC", color = Color.White, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it },
                        label = { Text("IP:Puerto (ej: 192.168.1.16:8765)") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = token,
                        onValueChange = { token = it },
                        label = { Text("PIN de seguridad") },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        savePrefs()
                        connect(forceReconnect = true)
                        showConfigDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF))
                ) {
                    Text("Guardar y Conectar", color = Color.Black, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfigDialog = false }) {
                    Text("Cerrar", color = Color.Gray)
                }
            }
        )
    }

    if (showAlertDialog) {
        AlertDialog(
            onDismissRequest = {
                savePrefs()
                showAlertDialog = false
            },
            containerColor = Color(0xFF14171F),
            title = { Text("Alertas de Temperatura", color = Color.White, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Alarma sonora activa", color = Color.White, fontSize = 15.sp)
                        Switch(checked = alertsEnabled, onCheckedChange = { alertsEnabled = it })
                    }

                    Column {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Límite CPU", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold)
                            Text("${cpuLimit.toInt()} °C", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                        Slider(
                            value = cpuLimit,
                            onValueChange = { cpuLimit = it },
                            valueRange = 50f..100f,
                            steps = 49
                        )
                    }

                    Column {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Límite GPU", color = Color(0xFFFFB300), fontWeight = FontWeight.Bold)
                            Text("${gpuLimit.toInt()} °C", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                        Slider(
                            value = gpuLimit,
                            onValueChange = { gpuLimit = it },
                            valueRange = 50f..100f,
                            steps = 49
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        savePrefs()
                        showAlertDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF))
                ) {
                    Text("Guardar", color = Color.Black, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { playAlertBeep() }) {
                    Text("🔊 Probar sonido", color = Color(0xFFFFB300))
                }
            }
        )
    }
}

@Composable
fun PageThermalFocus(
    stats: PcStats,
    isConnecting: Boolean,
    cpuMax: Float,
    gpuMax: Float,
    cpuLimit: Float,
    gpuLimit: Float,
    alertsEnabled: Boolean,
    cpuTempHist: List<Float>,
    gpuTempHist: List<Float>,
    onResetPeaks: () -> Unit,
    onOpenConfig: () -> Unit,
    onOpenAlerts: () -> Unit,
    sendCmd: (String) -> Unit
) {
    var timeStr by remember { mutableStateOf("00:00") }
    LaunchedEffect(Unit) {
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        while (true) {
            timeStr = fmt.format(Date())
            delay(1000)
        }
    }

    val statusDotColor = when {
        stats.connected -> Color(0xFF00E676)
        isConnecting -> Color(0xFFFFB300)
        else -> Color(0xFFFF5252)
    }
    val statusLabel = when {
        stats.connected -> "DESK-PC  ·  MONITOR TÉRMICO"
        isConnecting -> "RECONECTANDO..."
        else -> "SIN SEÑAL  ·  TOCAR PARA CONFIGURAR"
    }

    val gpuExtra = buildList {
        if (stats.gpuLoad != "--") add("USO ${stats.gpuLoad}")
        if (stats.gpuPower != "--") add(stats.gpuPower)
        if (stats.gpuFan != "--") add(stats.gpuFan)
    }.joinToString(" · ").ifEmpty { "LÍMITE ${gpuLimit.toInt()}°C" }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xFF13161E))
                    .border(1.dp, Color(0xFF232836), RoundedCornerShape(50))
                    .clickable { onOpenConfig() }
                    .padding(horizontal = 14.dp, vertical = 7.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(statusDotColor)
                )
                Text(
                    text = statusLabel,
                    color = Color(0xFFB0B8C8),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = if (alertsEnabled) "🔔 ${cpuLimit.toInt()}° / ${gpuLimit.toInt()}°" else "🔕 SILENCIADO",
                    color = if (alertsEnabled) Color(0xFFFFB300) else Color(0xFF6B7280),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF13161E))
                        .border(1.dp, if (alertsEnabled) Color(0xFF4A3810) else Color(0xFF232836), RoundedCornerShape(8.dp))
                        .clickable { onOpenAlerts() }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                )
                Text(
                    text = "RESET MAX",
                    color = Color(0xFF6B7280),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF13161E))
                        .clickable { onResetPeaks() }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MediaIconBtn("⏯", 34) { sendCmd("""{"action":"media","key":"media_play_pause"}""") }
                    MediaIconBtn("🔉", 34) { sendCmd("""{"action":"media","key":"vol_down"}""") }
                    MediaIconBtn("🔊", 34) { sendCmd("""{"action":"media","key":"vol_up"}""") }
                }
                Text(timeStr, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Light)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            ThermalHeroCard(
                title = "CPU TEMP",
                temp = stats.cpuTempNum,
                maxTemp = cpuMax,
                limit = cpuLimit,
                extraLabel = "CARGA ${stats.cpu.toInt()}%  ·  LÍMITE ${cpuLimit.toInt()}°C",
                idleColor = Color(0xFF00E5FF),
                history = cpuTempHist,
                modifier = Modifier.weight(1f)
            )
            ThermalHeroCard(
                title = "GPU TEMP",
                temp = stats.gpuTempNum,
                maxTemp = gpuMax,
                limit = gpuLimit,
                extraLabel = gpuExtra,
                idleColor = Color(0xFF4ADE80),
                history = gpuTempHist,
                modifier = Modifier.weight(1f)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().height(74.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            MiniStatBar(
                label = "RAM",
                value = "${String.format(Locale.US, "%.1f", stats.ramUsedGb)} / ${stats.ramTotalGb} GB",
                percent = "${stats.ram.toInt()}%",
                progress = stats.ram.toFloat() / 100f,
                color = Color(0xFFA78BFA),
                modifier = Modifier.weight(1f)
            )
            MiniStatBar(
                label = "DISCO C:",
                value = "Almacenamiento",
                percent = "${stats.disk.toInt()}%",
                progress = stats.disk.toFloat() / 100f,
                color = Color(0xFF38BDF8),
                modifier = Modifier.weight(1f)
            )
            val netTxt = if (stats.netSpeedMb >= 1.0) {
                "${String.format(Locale.US, "%.1f", stats.netSpeedMb)} MB/s"
            } else {
                "${String.format(Locale.US, "%.0f", stats.netSpeedMb * 1024)} KB/s"
            }
            MiniStatBar(
                label = "RED",
                value = "Total ${stats.netTotalMb.toInt()} MB",
                percent = netTxt,
                progress = (stats.netSpeedMb.toFloat() / 15f).coerceIn(0f, 1f),
                color = Color(0xFFFBBF24),
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
fun ThermalHeroCard(
    title: String,
    temp: Float,
    maxTemp: Float,
    limit: Float,
    extraLabel: String,
    idleColor: Color,
    history: List<Float>,
    modifier: Modifier
) {
    val activeColor = thermalColor(temp, limit, idleColor)
    val statusText = thermalStatus(temp, limit)
    val tempDisplay = if (temp > 0f) "${temp.toInt()}" else "--"
    val maxDisplay = if (maxTemp > 0f) "${maxTemp.toInt()}°C" else "--"

    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(26.dp))
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF11141C), Color(0xFF0A0C10))
                )
            )
            .border(1.5.dp, activeColor.copy(alpha = 0.55f), RoundedCornerShape(26.dp))
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.42f)
                .align(Alignment.BottomCenter)
        ) {
            if (history.size < 2) return@Canvas
            val w = size.width
            val h = size.height
            val stepX = w / (history.size - 1)
            val linePath = Path()
            val fillPath = Path()

            history.forEachIndexed { i, v ->
                val x = i * stepX
                val ratio = ((v - 20f) / 80f).coerceIn(0.05f, 1f)
                val y = h - (ratio * h * 0.85f)
                if (i == 0) {
                    linePath.moveTo(x, y)
                    fillPath.moveTo(x, h)
                    fillPath.lineTo(x, y)
                } else {
                    linePath.lineTo(x, y)
                    fillPath.lineTo(x, y)
                }
            }
            fillPath.lineTo(w, h)
            fillPath.close()

            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(
                    colors = listOf(activeColor.copy(alpha = 0.30f), Color.Transparent)
                )
            )
            drawPath(
                path = linePath,
                color = activeColor,
                style = Stroke(width = 4.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    color = activeColor,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 2.sp
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(activeColor.copy(alpha = 0.16f))
                        .border(1.dp, activeColor.copy(alpha = 0.5f), RoundedCornerShape(50))
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text(statusText, color = activeColor, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }

            Row(verticalAlignment = Alignment.Top) {
                Text(
                    text = tempDisplay,
                    color = Color.White,
                    fontSize = 112.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-4).sp
                )
                Text(
                    text = "°C",
                    color = activeColor,
                    fontSize = 36.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(top = 16.dp, start = 4.dp)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = extraLabel,
                    color = Color(0xFFD1D5DB),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
                Text(
                    text = "MAX $maxDisplay",
                    color = Color(0xFF9CA3AF),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
fun MiniStatBar(
    label: String,
    value: String,
    percent: String,
    progress: Float,
    color: Color,
    modifier: Modifier
) {
    Column(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF0F1117))
            .border(1.dp, Color(0xFF1E222D), RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = color, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Text(percent, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
        LinearProgressIndicator(
            progress = { progress.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
            color = color,
            trackColor = Color(0xFF1E222D)
        )
        Text(value, color = Color(0xFF6B7280), fontSize = 11.sp, maxLines = 1)
    }
}

@Composable
fun PageClockAndMedia(
    stats: PcStats,
    onOpenConfig: () -> Unit,
    sendCmd: (String) -> Unit
) {
    var hhmm by remember { mutableStateOf("00:00") }
    var sec by remember { mutableStateOf("00") }
    var dateStr by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        val fTime = SimpleDateFormat("HH:mm", Locale.getDefault())
        val fSec = SimpleDateFormat("ss", Locale.getDefault())
        val fDate = SimpleDateFormat("EEEE d MMMM", Locale("es", "AR"))
        while (true) {
            val now = Date()
            hhmm = fTime.format(now)
            sec = fSec.format(now)
            dateStr = fDate.format(now).replaceFirstChar { it.uppercase() }
            delay(1000)
        }
    }

    Row(
        modifier = Modifier.fillMaxSize(),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            verticalArrangement = Arrangement.Center
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Text(hhmm, color = Color.White, fontSize = 104.sp, fontWeight = FontWeight.Light, letterSpacing = (-3).sp)
                Text(sec, color = Color(0xFF6B7280), fontSize = 30.sp, fontWeight = FontWeight.Light, modifier = Modifier.padding(top = 20.dp, start = 6.dp))
            }
            Text(dateStr, color = Color(0xFF9CA3AF), fontSize = 22.sp)
            Spacer(Modifier.height(16.dp))
            Text(
                text = "CPU ${if (stats.cpuTempNum > 0f) "${stats.cpuTempNum.toInt()}°C" else "--"}   ·   GPU ${if (stats.gpuTempNum > 0f) "${stats.gpuTempNum.toInt()}°C" else "--"}",
                color = Color(0xFF00E5FF),
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { onOpenConfig() }
            )
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(0.75f)
                .clip(RoundedCornerShape(26.dp))
                .background(Brush.linearGradient(listOf(Color(0xFF1A1426), Color(0xFF10121A))))
                .border(1.dp, Color(0xFF28223A), RoundedCornerShape(26.dp))
                .padding(24.dp)
        ) {
            Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Box(
                        modifier = Modifier
                            .size(76.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(Brush.linearGradient(listOf(Color(0xFFFF6B6B), Color(0xFF7C3AED), Color(0xFF00E5FF)))),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("♫", color = Color.White, fontSize = 34.sp)
                    }
                    Column {
                        Text("MEDIA CONTROL", color = Color(0xFFC084FC), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                        Spacer(Modifier.height(4.dp))
                        Text("Audio del Sistema", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                        Text("Control directo en Windows", color = Color(0xFF9CA3AF), fontSize = 13.sp)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        MediaIconBtn("⏮", 52) { sendCmd("""{"action":"media","key":"media_prev"}""") }
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(CircleShape)
                                .background(Color.White)
                                .clickable { sendCmd("""{"action":"media","key":"media_play_pause"}""") },
                            contentAlignment = Alignment.Center
                        ) {
                            Text("⏯", color = Color.Black, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                        }
                        MediaIconBtn("⏭", 52) { sendCmd("""{"action":"media","key":"media_next"}""") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        MediaIconBtn("🔇", 46) { sendCmd("""{"action":"media","key":"vol_mute"}""") }
                        MediaIconBtn("🔉", 46) { sendCmd("""{"action":"media","key":"vol_down"}""") }
                        MediaIconBtn("🔊", 46) { sendCmd("""{"action":"media","key":"vol_up"}""") }
                    }
                }
            }
        }
    }
}

@Composable
fun PageControlDeckPro(sendCmd: (String) -> Unit) {
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("CONTROL DECK", color = Color(0xFF9CA3AF), fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
        Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            DeckTile("🎮", "Steam", Color(0xFF38BDF8), Modifier.weight(1f)) { sendCmd("""{"action":"launch","app":"steam"}""") }
            DeckTile("⚔", "Battle.net", Color(0xFF60A5FA), Modifier.weight(1f)) { sendCmd("""{"action":"launch","app":"battlenet"}""") }
            DeckTile("🎵", "Spotify", Color(0xFF4ADE80), Modifier.weight(1f)) { sendCmd("""{"action":"launch","app":"spotify"}""") }
            DeckTile("🖥", "Task Manager", Color(0xFF00E5FF), Modifier.weight(1f)) { sendCmd("""{"action":"launch","app":"taskmgr"}""") }
        }
        Row(modifier = Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            DeckTile("⌨", "Terminal", Color(0xFFA78BFA), Modifier.weight(1f)) { sendCmd("""{"action":"launch","app":"terminal"}""") }
            DeckTile("📁", "Explorador", Color(0xFFFBBF24), Modifier.weight(1f)) { sendCmd("""{"action":"launch","app":"explorer"}""") }
            DeckTile("🔒", "Bloquear PC", Color(0xFFF472B6), Modifier.weight(1f)) { sendCmd("""{"action":"power","mode":"lock"}""") }
            DeckTile("🌙", "Suspender", Color(0xFFF87171), Modifier.weight(1f)) { sendCmd("""{"action":"power","mode":"sleep"}""") }
        }
    }
}

@Composable
fun PageProcessesPro(stats: PcStats, sendCmd: (String) -> Unit) {
    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("PROCESOS ACTIVOS (TOP RAM)", color = Color(0xFF9CA3AF), fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
            items(stats.procs) { proc ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF0F1117))
                        .border(1.dp, Color(0xFF1E222D), RoundedCornerShape(16.dp))
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(proc.name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(2.dp))
                        Text("PID ${proc.pid}  ·  ${proc.mem}% RAM", color = Color(0xFF9CA3AF), fontSize = 12.sp)
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF3B151A))
                            .border(1.dp, Color(0xFF7F1D1D), RoundedCornerShape(10.dp))
                            .clickable { sendCmd("""{"action":"kill","pid":${proc.pid}}""") }
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    ) {
                        Text("Finalizar", color = Color(0xFFFCA5A5), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
fun DeckTile(icon: String, label: String, accent: Color, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(22.dp))
            .background(Color(0xFF0F1117))
            .border(1.dp, Color(0xFF1E222D), RoundedCornerShape(22.dp))
            .clickable { onClick() }
            .padding(20.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(icon, fontSize = 36.sp)
        Spacer(Modifier.height(10.dp))
        Text(label, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Box(modifier = Modifier.width(28.dp).height(3.dp).clip(CircleShape).background(accent))
    }
}

@Composable
fun MediaIconBtn(symbol: String, sizeDp: Int, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(CircleShape)
            .background(Color(0xFF1E202B))
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(symbol, color = Color.White, fontSize = (sizeDp * 0.42f).sp)
    }
}
