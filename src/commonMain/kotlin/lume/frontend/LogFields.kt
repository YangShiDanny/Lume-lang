package lume.frontend

/**
 * zerolog 风格结构化字段：二进制 TLV 编码，JVM / Native 共用同一份定义。
 *
 * 布局（小端）：
 *   field := type:u8, key_len:u8, key:bytes, value
 *   type 0 = str  -> len:u16 + bytes
 *   type 1 = i64  -> 8 bytes
 *   type 2 = f64  -> IEEE754 8 bytes
 *   type 3 = bool -> 1 byte
 *
 * 这样热路径只需要一次 memcpy；字段解析交给宿主回调线程，符合 runtime 的
 * "热路径只编码，不格式化" 约定。
 */
class LogFields {
    private val buf = ArrayList<Byte>(64)

    fun str(key: String, value: String): LogFields = apply {
        head(0, key)
        val bytes = value.encodeToByteArray()
        val len = bytes.size.coerceAtMost(0xFFFF)
        byte(len and 0xFF)
        byte((len shr 8) and 0xFF)
        for (i in 0 until len) byte(bytes[i].toInt())
    }

    fun int(key: String, value: Long): LogFields = apply {
        head(1, key)
        for (shift in 0 until 64 step 8) byte((value ushr shift).toInt() and 0xFF)
    }

    fun double(key: String, value: Double): LogFields = apply {
        head(2, key)
        val bits = value.toBits()
        for (shift in 0 until 64 step 8) byte((bits ushr shift).toInt() and 0xFF)
    }

    fun bool(key: String, value: Boolean): LogFields = apply {
        head(3, key)
        byte(if (value) 1 else 0)
    }

    private fun head(type: Int, key: String) {
        val bytes = key.encodeToByteArray()
        val len = bytes.size.coerceAtMost(0xFF)
        byte(type)
        byte(len)
        for (i in 0 until len) byte(bytes[i].toInt())
    }

    private fun byte(v: Int) {
        buf.add(v.toByte())
    }

    fun toByteArray(): ByteArray = ByteArray(buf.size) { buf[it] }

    sealed class Value {
        data class Str(val value: String) : Value() {
            override fun toString(): String = value
        }

        data class Int(val value: Long) : Value() {
            override fun toString(): String = value.toString()
        }

        data class Double(val value: kotlin.Double) : Value() {
            override fun toString(): String = value.toString()
        }

        data class Bool(val value: Boolean) : Value() {
            override fun toString(): String = value.toString()
        }
    }

    companion object {
        /** 解析 runtime 回调拿到的 TLV；遇到截断或损坏的字段停在出错处，已解析部分仍返回。 */
        fun parse(src: ByteArray): Map<String, Value> {
            val result = LinkedHashMap<String, Value>()
            var i = 0
            while (i < src.size) {
                val type = src[i++].toInt() and 0xFF
                if (i >= src.size) break
                val keyLen = src[i++].toInt() and 0xFF
                if (keyLen == 0 || i + keyLen > src.size) break
                val key = src.copyOfRange(i, i + keyLen).decodeToString()
                i += keyLen
                val value: Value? = when (type) {
                    0 -> {
                        if (i + 2 > src.size) null
                        else {
                            val len = (src[i].toInt() and 0xFF) or ((src[i + 1].toInt() and 0xFF) shl 8)
                            i += 2
                            if (i + len > src.size) null
                            else {
                                val s = src.copyOfRange(i, i + len).decodeToString()
                                i += len
                                Value.Str(s)
                            }
                        }
                    }
                    1 -> {
                        if (i + 8 > src.size) null
                        else {
                            var bits = 0L
                            for (shift in 0 until 64 step 8) {
                                bits = bits or ((src[i++].toInt() and 0xFF).toLong() shl shift)
                            }
                            Value.Int(bits)
                        }
                    }
                    2 -> {
                        if (i + 8 > src.size) null
                        else {
                            var bits = 0L
                            for (shift in 0 until 64 step 8) {
                                bits = bits or ((src[i++].toInt() and 0xFF).toLong() shl shift)
                            }
                            Value.Double(kotlin.Double.fromBits(bits))
                        }
                    }
                    3 -> {
                        if (i >= src.size) null
                        else {
                            val v = src[i++].toInt() != 0
                            Value.Bool(v)
                        }
                    }
                    else -> null
                }
                if (value == null) break
                result[key] = value
            }
            return result
        }
    }
}
