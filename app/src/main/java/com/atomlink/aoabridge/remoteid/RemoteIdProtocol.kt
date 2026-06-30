package com.atomlink.aoabridge.remoteid

import com.atomlink.aoabridge.mission.WaypointProtocol

object RemoteIdProtocol {
    const val SUB_REMOTE_ID_WRITE = 0x6E
    const val SUB_REMOTE_ID_READ = 0x73

    data class Config(
        val regionCode: String = "US",
        val registryCode: String = "",
        val productType: Int = 2,
        val registryId: String = "",
    )

    fun buildRemoteIdWriteFrame(
        config: Config,
        operatorId: String = "",
        selfId: String = "",
    ): ByteArray {
        val json = compactJson(
            linkedMapOf(
                "region_code" to config.regionCode,
                "region_name" to "",
                "registry_code" to config.registryCode,
                "product_type" to config.productType.coerceIn(0, 3),
                "registry_id" to config.registryId,
                "operator_id" to operatorId,
                "self_id" to selfId,
            )
        )
        val payload = byteArrayOf(0x01) + json.toByteArray(Charsets.UTF_8)
        return WaypointProtocol.buildKFrameWithSub(
            WaypointProtocol.CMD_MEDIA,
            SUB_REMOTE_ID_WRITE,
            payload,
        )
    }

    fun buildRemoteIdReadFrame(): ByteArray =
        WaypointProtocol.buildKFrameWithSub(
            WaypointProtocol.CMD_MEDIA,
            SUB_REMOTE_ID_READ,
            byteArrayOf(0x00),
        )

    private fun compactJson(fields: LinkedHashMap<String, Any?>): String = buildString {
        append('{')
        fields.entries.forEachIndexed { index, entry ->
            if (index > 0) {
                append(',')
            }
            append(jsonString(entry.key))
            append(':')
            append(jsonValue(entry.value))
        }
        append('}')
    }

    private fun jsonValue(value: Any?): String = when (value) {
        null -> "null"
        is Number, is Boolean -> value.toString()
        else -> jsonString(value.toString())
    }

    private fun jsonString(value: String): String = buildString {
        append('"')
        value.forEach { ch ->
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        append("\\u")
                        append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        append('"')
    }
}
