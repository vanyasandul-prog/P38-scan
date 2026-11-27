package com.royalalignment.p38probe

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlin.concurrent.thread

/**
 * P38 Probe: зонд для ThinkDiag 2 (классический Bluetooth, профиль SPP).
 *
 * Что делает: подключается к выбранному сопряжённому устройству по RFCOMM,
 * показывает в журнале всё, что приходит и уходит (hex + ASCII), позволяет
 * отправить свои байты или текст, умеет безопасный «зонд».
 *
 * Чего НЕ делает: не шлёт запросов в шину автомобиля. Зонд отправляет только
 * внутренние AT-команды адаптера (ATZ, ATI, ATE0, ATL0, ATRV, ATDP).
 */
@SuppressLint("MissingPermission")
class MainActivity : Activity() {

    private val sppUuid: UUID = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")

    private var adapter: BluetoothAdapter? = null
    private var devices: List<BluetoothDevice> = emptyList()

    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var connected = false
    @Volatile private var t0 = 0L
    private val writeLock = Any()

    // Только из UI-потока.
    private val logBuf = StringBuilder()

    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var spinner: Spinner
    private lateinit var input: EditText
    private lateinit var cbHex: CheckBox
    private lateinit var cbCr: CheckBox
    private lateinit var cbLf: CheckBox
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        adapter = getSystemService(BluetoothManager::class.java)?.adapter
        buildUi()
        log("P38 Probe 0.2  |  Android ${Build.VERSION.RELEASE}, ${Build.MODEL}")
        log("Запросов в шину автомобиля зонд не отправляет.")
        installCrashLogger()
        ensurePermission()
    }

    override fun onDestroy() {
        disconnect(quiet = true)
        super.onDestroy()
    }

    /** Фоновый поток, который не роняет приложение: любая ошибка уходит в журнал. */
    private fun bg(name: String, block: () -> Unit) {
        thread(name = name) {
            try {
                block()
            } catch (e: Throwable) {
                log("Ошибка в потоке $name: ${e.javaClass.simpleName}: ${e.message}")
                if (name == "bt-connect") setStatus("не подключено")
            }
        }
    }

    /** Если приложение всё же упадёт, трассировка покажется в журнале при следующем запуске. */
    private fun installCrashLogger() {
        val prefs = getSharedPreferences("p38probe", MODE_PRIVATE)
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = java.io.StringWriter()
                e.printStackTrace(java.io.PrintWriter(sw))
                prefs.edit().putString("crash", "поток ${t.name}\n$sw").commit()
            } catch (_: Throwable) {
            }
            old?.uncaughtException(t, e)
        }
        val last = prefs.getString("crash", null)
        if (last != null) {
            log("!!! ПРОШЛЫЙ ЗАПУСК УПАЛ:\n$last")
            prefs.edit().remove("crash").apply()
        }
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun button(text: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        return b
    }

    private fun weight(w: Float = 1f): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w)

    private fun buildUi() {
        val amber = Color.parseColor("#f1ae3d")
        val text = Color.parseColor("#e8e6e3")

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.parseColor("#101114"))
        root.setPadding(dp(12), dp(12), dp(12), dp(12))

        val title = TextView(this)
        title.text = "P38 Probe · ThinkDiag 2 (SPP)"
        title.setTextColor(amber)
        title.textSize = 20f
        title.typeface = Typeface.DEFAULT_BOLD
        root.addView(title)

        status = TextView(this)
        status.text = "не подключено"
        status.setTextColor(text)
        status.textSize = 14f
        root.addView(status)

        spinner = Spinner(this)
        root.addView(
            spinner,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val row1 = LinearLayout(this)
        row1.orientation = LinearLayout.HORIZONTAL
        row1.addView(button("Обновить список") { ensurePermission() }, weight())
        row1.addView(button("Подключить") { connect() }, weight())
        row1.addView(button("Отключить") { disconnect() }, weight())
        root.addView(row1)

        val row2 = LinearLayout(this)
        row2.orientation = LinearLayout.HORIZONTAL
        row2.addView(button("Зонд (AT)") { probe() }, weight())
        row2.addView(button("Копировать") { copyLog() }, weight())
        row2.addView(button("Отправить лог") { shareLog() }, weight())
        row2.addView(button("Очистить") { clearLog() }, weight())
        root.addView(row2)

        val row3 = LinearLayout(this)
        row3.orientation = LinearLayout.HORIZONTAL
        input = EditText(this)
        input.hint = "команда: ATZ  или  hex: 01 00"
        input.setHintTextColor(Color.GRAY)
        input.setTextColor(text)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        input.setSingleLine(true)
        row3.addView(input, weight(1f))
        row3.addView(button("Послать") { onSendClicked() })
        root.addView(row3)

        val row4 = LinearLayout(this)
        row4.orientation = LinearLayout.HORIZONTAL
        cbHex = CheckBox(this)
        cbHex.text = "HEX"
        cbHex.setTextColor(text)
        cbCr = CheckBox(this)
        cbCr.text = "+CR"
        cbCr.setTextColor(text)
        cbCr.isChecked = true
        cbLf = CheckBox(this)
        cbLf.text = "+LF"
        cbLf.setTextColor(text)
        row4.addView(cbHex)
        row4.addView(cbCr)
        row4.addView(cbLf)
        root.addView(row4)

        logView = TextView(this)
        logView.typeface = Typeface.MONOSPACE
        logView.textSize = 12f
        logView.setTextColor(Color.parseColor("#d7d3cc"))
        logView.setTextIsSelectable(true)
        scroll = ScrollView(this)
        scroll.addView(
            logView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        setContentView(root)
    }

    private fun setStatus(s: String) {
        runOnUiThread { status.text = s }
    }

    private fun log(s: String) {
        runOnUiThread {
            logBuf.append(s).append('\n')
            if (logBuf.length > 300_000) logBuf.delete(0, 100_000)
            logView.text = logBuf.toString()
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun clearLog() {
        logBuf.setLength(0)
        logView.text = ""
    }

    private fun copyLog() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("p38 probe log", logBuf.toString()))
        Toast.makeText(this, "Лог скопирован", Toast.LENGTH_SHORT).show()
    }

    private fun shareLog() {
        val text = logBuf.toString().takeLast(120_000)
        val i = Intent(Intent.ACTION_SEND)
        i.type = "text/plain"
        i.putExtra(Intent.EXTRA_SUBJECT, "P38 Probe log")
        i.putExtra(Intent.EXTRA_TEXT, text)
        startActivity(Intent.createChooser(i, "Отправить лог"))
    }

    // ---------------------------------------------------------------- Bluetooth

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermission() {
        if (hasConnectPermission()) {
            refreshDevices()
        } else {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasConnectPermission()) {
            refreshDevices()
        } else {
            log("Нет разрешения «Устройства поблизости». Разреши его в настройках приложения.")
        }
    }

    private fun looksLikeThinkDiag(d: BluetoothDevice): Boolean {
        val n = d.name ?: return false
        val digits = n.length in 10..14 && n.all { it.isDigit() }
        return digits || n.contains("think", ignoreCase = true) || n.contains("TKD", ignoreCase = true)
    }

    private fun refreshDevices() {
        val ad = adapter
        if (ad == null) {
            log("Bluetooth на этом устройстве недоступен")
            return
        }
        if (!ad.isEnabled) log("Bluetooth выключен. Включи его и нажми «Обновить список».")
        devices = ad.bondedDevices.toList().sortedBy { it.name ?: "" }
        val names = devices.map { "${it.name ?: "?"}  (${it.address})" }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
        val idx = devices.indexOfFirst { looksLikeThinkDiag(it) }
        if (idx >= 0) spinner.setSelection(idx)
        log("Сопряжённых устройств: ${devices.size}" + if (idx >= 0) " (ThinkDiag выбран автоматически)" else "")
    }

    private fun rfcommChannel(dev: BluetoothDevice, channel: Int): BluetoothSocket {
        val m = dev.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
        return m.invoke(dev, channel) as BluetoothSocket
    }

    private fun connect() {
        if (connected) {
            log("Уже подключено")
            return
        }
        val i = spinner.selectedItemPosition
        if (i < 0 || i >= devices.size) {
            log("Выбери устройство в списке")
            return
        }
        val dev = devices[i]
        setStatus("подключаюсь…")
        // cancelDiscovery() не вызываем: на Android 12+ ему нужно разрешение BLUETOOTH_SCAN,
        // а поиск устройств мы не запускаем.
        bg("bt-connect") {
            val attempts: List<Pair<String, () -> BluetoothSocket>> = listOf(
                "SPP (защищённый)" to { dev.createRfcommSocketToServiceRecord(sppUuid) },
                "SPP (обычный)" to { dev.createInsecureRfcommSocketToServiceRecord(sppUuid) },
                "RFCOMM канал 1" to { rfcommChannel(dev, 1) }
            )
            for ((label, make) in attempts) {
                var s: BluetoothSocket? = null
                try {
                    log("Пробую: $label")
                    s = make()
                    s.connect()
                    socket = s
                    out = s.outputStream
                    connected = true
                    t0 = SystemClock.elapsedRealtime()
                    log("Подключено: $label")
                    setStatus("подключено")
                    readLoop(s.inputStream)
                    return@bg
                } catch (e: Exception) {
                    log("  не вышло: ${e.javaClass.simpleName}: ${e.message}")
                    try {
                        s?.close()
                    } catch (_: IOException) {
                    }
                }
            }
            setStatus("не подключено")
            log("Ни один способ не сработал. Проверь: донгл в разъёме, зажигание включено, Diagzone и Thinkdiag+ закрыты.")
        }
    }

    private fun readLoop(stream: InputStream) {
        val buf = ByteArray(2048)
        try {
            while (connected) {
                val n = stream.read(buf)
                if (n < 0) break
                if (n > 0) logBytes("RX", buf.copyOf(n))
            }
        } catch (e: IOException) {
            if (connected) log("Чтение прервано: ${e.message}")
        } finally {
            disconnect(quiet = true)
            log("Соединение закрыто")
        }
    }

    private fun disconnect(quiet: Boolean = false) {
        val was = connected
        connected = false
        try {
            socket?.close()
        } catch (_: IOException) {
        }
        socket = null
        out = null
        setStatus("не подключено")
        if (!quiet && was) log("Отключено")
    }

    private fun logBytes(dir: String, b: ByteArray) {
        val ms = SystemClock.elapsedRealtime() - t0
        val hex = b.joinToString(" ") { "%02X".format(it) }
        val asc = String(CharArray(b.size) { k ->
            val c = b[k].toInt() and 0xFF
            if (c in 32..126) c.toChar() else '.'
        })
        log("[%6d ms] %s %3d  %s  |%s|".format(ms, dir, b.size, hex, asc))
    }

    private fun writeNow(bytes: ByteArray): Boolean {
        val o = out
        if (!connected || o == null) {
            log("Нет соединения")
            return false
        }
        return try {
            synchronized(writeLock) {
                o.write(bytes)
                o.flush()
            }
            logBytes("TX", bytes)
            true
        } catch (e: IOException) {
            log("Ошибка отправки: ${e.message}")
            false
        }
    }

    // ---------------------------------------------------------------- Отправка и зонд

    private fun onSendClicked() {
        val txt = input.text.toString()
        var data: ByteArray
        if (cbHex.isChecked) {
            val clean = txt.replace(Regex("0x|\\s|,"), "")
            val ok = clean.isNotEmpty() && clean.length % 2 == 0 &&
                clean.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
            if (!ok) {
                log("HEX: нужны пары символов 0-9 A-F, например 01 00")
                return
            }
            data = ByteArray(clean.length / 2) { k ->
                clean.substring(k * 2, k * 2 + 2).toInt(16).toByte()
            }
        } else {
            data = txt.toByteArray(Charsets.ISO_8859_1)
        }
        if (cbCr.isChecked) data += byteArrayOf(13)
        if (cbLf.isChecked) data += byteArrayOf(10)
        if (data.isEmpty()) return
        val payload = data
        bg("bt-send") { writeNow(payload) }
    }

    /**
     * Безопасный зонд: слушает тишину, затем шлёт только внутренние AT-команды
     * адаптера. Никаких запросов 01xx и ничего в шину автомобиля.
     */
    private fun probe() {
        if (!connected) {
            log("Сначала подключись")
            return
        }
        bg("bt-probe") {
            log("=== ЗОНД: слушаю 3 секунды ===")
            Thread.sleep(3000)
            val steps = listOf("ATZ", "ATI", "ATE0", "ATL0", "ATRV", "ATDP")
            for (cmd in steps) {
                if (!connected) break
                log("=== отправляю $cmd ===")
                writeNow((cmd + "\r").toByteArray(Charsets.ISO_8859_1))
                Thread.sleep(if (cmd == "ATZ") 2500L else 1200L)
            }
            log("=== ЗОНД закончен. Нажми «Отправить лог» ===")
        }
    }
}
