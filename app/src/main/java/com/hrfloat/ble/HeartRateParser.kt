package com.hrfloat.ble

/**
 * 解析标准蓝牙心率测量特征（0x2A37）的值。
 * flags 第 0 位为 1 时心率是 uint16，否则是 uint8。
 */
object HeartRateParser {

    fun parse(value: ByteArray?): Int? {
        if (value == null || value.size < 2) return null
        val flags = value[0].toInt() and 0xFF
        val bpm = if (flags and 0x01 != 0) {
            if (value.size < 3) return null
            (value[1].toInt() and 0xFF) or ((value[2].toInt() and 0xFF) shl 8)
        } else {
            value[1].toInt() and 0xFF
        }
        return bpm.takeIf { it in 20..250 }
    }
}
