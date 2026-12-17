package kr.veteranit.obdhelper

/** ELM327 응답을 해석한다. 공백 없는 응답(ATS0) 기준이며 공백이 있어도 처리한다. */
object ObdParser {

    /** ATDPN 응답으로 CAN 프로토콜(6~9)인지 판단한다. "A6"처럼 자동 선택 표시가 붙을 수 있다. */
    fun isCanProtocol(dpn: String): Boolean {
        val s = dpn.trim().uppercase()
        val n = if (s.length == 2 && s.startsWith("A")) s.substring(1) else s
        return n.firstOrNull() in '6'..'9'
    }

    /**
     * 응답을 메시지 단위로 나눈다.
     * 멀티프레임 CAN 응답은 "014" 같은 길이 줄 다음에 "0:", "1:" 줄이 이어진다.
     */
    private fun messages(raw: String): List<String> {
        val out = mutableListOf<String>()
        var multi: StringBuilder? = null
        for (line0 in raw.lines()) {
            val line = line0.replace(" ", "").uppercase()
            if (line.isEmpty() || line.startsWith("SEARCHING") || line == "OK") continue
            if (Regex("^[0-9A-F]{3}$").matches(line)) {
                multi?.let { out.add(it.toString()) }
                multi = StringBuilder()
                continue
            }
            val frame = Regex("^[0-9A-F]:(.*)$").find(line)
            if (frame != null && multi != null) {
                multi.append(frame.groupValues[1])
            } else {
                multi?.let { out.add(it.toString()) }
                multi = null
                out.add(line)
            }
        }
        multi?.let { out.add(it.toString()) }
        return out.filter { Regex("^[0-9A-F]+$").matches(it) }
    }

    private fun bytes(hex: String): List<Int> =
        hex.chunked(2).filter { it.length == 2 }.map { it.toInt(16) }

    private fun decodeDtc(b1: Int, b2: Int): String? {
        if (b1 == 0 && b2 == 0) return null
        val letter = "PCBU"[b1 shr 6]
        return String.format("%c%d%X%02X", letter, (b1 shr 4) and 0x3, b1 and 0xF, b2)
    }

    /** 03(확정), 07(대기), 0A(영구) 응답에서 고장코드 목록을 뽑는다. */
    fun parseDtcs(raw: String, mode: String, isCan: Boolean): List<String> {
        if (raw.contains("NO DATA", ignoreCase = true)) return emptyList()
        val respId = (mode.toInt(16) + 0x40).toString(16).uppercase().padStart(2, '0')
        val codes = linkedSetOf<String>()
        for (msg in messages(raw)) {
            if (!msg.startsWith(respId)) continue
            var data = bytes(msg.substring(2))
            if (isCan && data.isNotEmpty()) data = data.drop(1) // 첫 바이트는 코드 개수
            data.chunked(2).filter { it.size == 2 }.forEach { (a, b) ->
                decodeDtc(a, b)?.let { codes.add(it) }
            }
        }
        return codes.toList()
    }

    /** "01xx" 요청의 응답에서 데이터 바이트만 돌려준다. */
    fun pidData(raw: String, pid: String): List<Int>? {
        val head = "41" + pid.uppercase()
        val msg = messages(raw).firstOrNull { it.startsWith(head) } ?: return null
        return bytes(msg.substring(head.length))
    }

    /** 0101 응답: 경고등 상태와 저장된 코드 수 */
    fun parseMonitorStatus(raw: String): String {
        val d = pidData(raw, "01") ?: return "상태 응답 없음"
        if (d.isEmpty()) return "상태 응답 없음"
        val mil = d[0] and 0x80 != 0
        val count = d[0] and 0x7F
        return "엔진 경고등: ${if (mil) "켜짐" else "꺼짐"} / 저장된 고장코드 수: $count"
    }

    /** 실시간 값: 요청 PID, 이름, 계산식 */
    data class LivePid(val pid: String, val name: String, val calc: (List<Int>) -> String)

    val LIVE_PIDS = listOf(
        LivePid("0C", "엔진 RPM") { d -> "%.0f rpm".format((d[0] * 256 + d[1]) / 4.0) },
        LivePid("05", "냉각수 온도") { d -> "${d[0] - 40} ℃" },
        LivePid("0B", "MAP 흡기압") { d -> "${d[0]} kPa" },
        LivePid("33", "대기압") { d -> "${d[0]} kPa" },
        LivePid("06", "단기 연료 트림") { d -> "%.1f %%".format((d[0] - 128) * 100 / 128.0) },
        LivePid("07", "장기 연료 트림") { d -> "%.1f %%".format((d[0] - 128) * 100 / 128.0) },
        LivePid("0F", "흡기 온도") { d -> "${d[0] - 40} ℃" },
        LivePid("11", "스로틀 위치") { d -> "%.1f %%".format(d[0] * 100 / 255.0) },
        LivePid("42", "모듈 전압") { d -> "%.2f V".format((d[0] * 256 + d[1]) / 1000.0) },
    )
}
