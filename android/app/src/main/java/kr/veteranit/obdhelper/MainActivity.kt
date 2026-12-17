package kr.veteranit.obdhelper

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@SuppressLint("MissingPermission")
class MainActivity : AppCompatActivity() {

    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView
    private var elm: Elm327Ble? = null
    private var isCan = true

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res.values.all { it }) startScan() else log("블루투스 권한이 필요합니다.")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        logView = findViewById(R.id.log)
        scroll = findViewById(R.id.scroll)

        findViewById<Button>(R.id.btnConnect).setOnClickListener { requestPermsAndScan() }
        findViewById<Button>(R.id.btnReadDtc).setOnClickListener { readDtcs() }
        findViewById<Button>(R.id.btnClearDtc).setOnClickListener { confirmClear() }
        findViewById<Button>(R.id.btnLive).setOnClickListener { readLive() }

        log("시동을 켜거나 키 ON 상태에서 [어댑터 연결]을 누르세요.")
    }

    override fun onDestroy() {
        elm?.close()
        super.onDestroy()
    }

    private fun log(msg: String) = runOnUiThread {
        val t = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())
        logView.append("[$t] $msg\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    // ---------- 연결 ----------

    private fun neededPerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun requestPermsAndScan() {
        val missing = neededPerms().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startScan() else permLauncher.launch(missing.toTypedArray())
    }

    private fun startScan() {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            log("휴대폰 블루투스를 켜 주세요.")
            return
        }
        val scanner = adapter.bluetoothLeScanner ?: run { log("BLE 검색을 할 수 없습니다."); return }
        val found = linkedMapOf<String, Pair<String, BluetoothDevice>>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.device.name ?: result.scanRecord?.deviceName ?: return
                found[result.device.address] = name to result.device
            }
        }
        log("어댑터 검색 중 (6초)…")
        scanner.startScan(cb)
        lifecycleScope.launch {
            delay(6_000)
            scanner.stopScan(cb)
            showDevices(found.values.toList())
        }
    }

    private fun showDevices(list: List<Pair<String, BluetoothDevice>>) {
        if (list.isEmpty()) {
            log("찾은 장치가 없습니다. 어댑터가 꽂혀 있고 불이 켜졌는지 확인하세요.")
            return
        }
        // OBD 어댑터로 보이는 이름을 위로
        val sorted = list.sortedByDescending { (n, _) ->
            listOf("KONNWEI", "OBD", "ELM", "VLINK", "V-LINK").any { n.uppercase().contains(it) }
        }
        AlertDialog.Builder(this)
            .setTitle("어댑터 선택")
            .setItems(sorted.map { "${it.first}\n${it.second.address}" }.toTypedArray()) { _, i ->
                connect(sorted[i].second)
            }
            .show()
    }

    private fun connect(device: BluetoothDevice) {
        lifecycleScope.launch {
            try {
                elm?.close()
                log("연결 중: ${device.name ?: device.address}")
                val e = Elm327Ble(this@MainActivity, device) { log(it) }
                e.connect()
                elm = e
                log("ATZ → ${e.send("ATZ", 5_000).replace("\n", " ")}")
                for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATSP0")) {
                    e.send(c)
                }
                // 첫 OBD 요청에서 프로토콜을 자동 탐색하므로 넉넉히 기다린다
                e.send("0100", 10_000)
                val dpn = e.send("ATDPN")
                isCan = ObdParser.isCanProtocol(dpn)
                val volt = e.send("ATRV")
                log("연결 완료 · 프로토콜 $dpn${if (isCan) " (CAN)" else ""} · 배터리 $volt")
            } catch (ex: Exception) {
                log("연결 실패: ${ex.message}")
            }
        }
    }

    // ---------- 진단 ----------

    private fun requireElm(): Elm327Ble? = elm ?: run { log("먼저 어댑터를 연결하세요."); null }

    private fun readDtcs() {
        val e = requireElm() ?: return
        lifecycleScope.launch {
            try {
                log("── 고장코드 ──")
                log(ObdParser.parseMonitorStatus(e.send("0101")))
                for ((mode, label) in listOf("03" to "확정", "07" to "대기 중", "0A" to "영구")) {
                    val codes = ObdParser.parseDtcs(e.send(mode, 6_000), mode, isCan)
                    log("[$label] " + if (codes.isEmpty()) "없음" else codes.joinToString(", "))
                }
            } catch (ex: Exception) {
                log("읽기 실패: ${ex.message}")
            }
        }
    }

    private fun confirmClear() {
        if (requireElm() == null) return
        AlertDialog.Builder(this)
            .setTitle("고장코드 삭제")
            .setMessage("시동 OFF, 키 ON 상태에서 하세요.\n프리즈 프레임과 모니터 결과도 함께 지워집니다.\n영구 코드는 지워지지 않습니다.")
            .setPositiveButton("삭제") { _, _ -> clearDtcs() }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun clearDtcs() {
        val e = elm ?: return
        lifecycleScope.launch {
            try {
                val r = e.send("04", 6_000)
                log(if (r.uppercase().contains("44")) "고장코드를 삭제했습니다." else "삭제 응답: $r")
            } catch (ex: Exception) {
                log("삭제 실패: ${ex.message}")
            }
        }
    }

    private fun readLive() {
        val e = requireElm() ?: return
        lifecycleScope.launch {
            log("── 실시간 값 ──")
            for (p in ObdParser.LIVE_PIDS) {
                try {
                    val d = ObdParser.pidData(e.send("01" + p.pid), p.pid)
                    log("${p.name}: " + if (d == null || d.isEmpty()) "지원 안 함" else p.calc(d))
                } catch (ex: Exception) {
                    log("${p.name}: ${ex.message}")
                }
            }
        }
    }
}
