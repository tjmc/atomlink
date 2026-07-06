package com.atomlink.aoabridge.remoteid

import com.atomlink.aoabridge.mission.MissionDebugJsonlLogger
import com.atomlink.aoabridge.telemetry.RemoteIdConfigLite
import com.divpundir.mavlink.api.MavFrame
import com.divpundir.mavlink.api.MavMessage
import com.divpundir.mavlink.definitions.common.OpenDroneIdBasicId
import com.divpundir.mavlink.definitions.common.OpenDroneIdOperatorId
import java.util.Locale

class RemoteIdManager(
    private val sendFrame: (ByteArray) -> Boolean,
    private val debugLogger: MissionDebugJsonlLogger? = null,
    private val onStatus: (String) -> Unit = {},
    private val localSystemId: UByte = 1u,
    private val localComponentId: UByte = 1u,
    private val odidComponentId: UByte = 236u,
) {
    private val lock = Any()

    private var config: RemoteIdProtocol.Config? = null
    private var selfId: String = ""
    private var operatorId: String = ""
    private var lastBasicIdType: String? = null
    private var pendingWrite: Boolean = false
    private var lastReadRequestMs: Long = 0L

    fun onFrame(frame: MavFrame<out MavMessage<*>>) {
        when (val message = frame.message) {
            is OpenDroneIdBasicId -> onBasicId(
                targetSystem = message.targetSystem,
                targetComponent = message.targetComponent,
                uasId = message.uasId,
                idType = message.idType.entry?.name,
            )
            is OpenDroneIdOperatorId -> onOperatorId(
                targetSystem = message.targetSystem,
                targetComponent = message.targetComponent,
                operatorId = message.operatorId,
            )
        }
    }

    fun onRemoteIdConfig(configLite: RemoteIdConfigLite?) {
        val entry = configLite?.entries?.firstOrNull() ?: return
        val normalized = normalizeConfig(
            RemoteIdProtocol.Config(
                regionCode = entry.regionCode,
                registryCode = synchronized(lock) { config?.registryCode.orEmpty() },
                productType = if (entry.ridType != 0) entry.ridType else synchronized(lock) { config?.productType ?: 2 },
                registryId = entry.registryId,
            )
        )

        var changed = false
        var flushPending = false
        synchronized(lock) {
            if (config != normalized) {
                config = normalized
                changed = true
            }
            val readbackSelfId = entry.selfId.trim()
            if (selfId.isBlank() && readbackSelfId.isNotBlank()) {
                selfId = readbackSelfId
                changed = true
            }
            val readbackOperatorId = entry.operatorId.trim()
            if (operatorId.isBlank() && readbackOperatorId.isNotBlank()) {
                operatorId = readbackOperatorId
                changed = true
            }
            flushPending = pendingWrite
            if (flushPending) {
                pendingWrite = false
            }
        }

        if (!changed && !flushPending) {
            return
        }

        debugLogger?.logInternalEvent(
            event = "remote_id_readback_applied",
            source = "remote_id",
            fields = linkedMapOf(
                "region_code" to normalized.regionCode,
                "registry_id" to normalized.registryId,
                "product_type" to normalized.productType,
                "operator_id" to entry.operatorId,
                "self_id" to entry.selfId,
                "flush_pending" to flushPending,
            ),
        )
        onStatus(
            "RID config from drone: region=${normalized.regionCode} registry=${normalized.registryId.ifBlank { "--" }} type=${normalized.productType}"
        )

        if (flushPending) {
            queueWrite(source = "readback_config")
        }
    }

    fun requestRead(): Boolean = sendReadRequest(reason = "startup")

    fun requestReadIfStale(reason: String, minIntervalMs: Long = 3_000L): Boolean {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (config != null) {
                return false
            }
            if (now - lastReadRequestMs < minIntervalMs) {
                return false
            }
        }
        return sendReadRequest(reason = reason)
    }

    private fun sendReadRequest(reason: String): Boolean {
        val frame = RemoteIdProtocol.buildRemoteIdReadFrame()
        if (!sendFrame(frame)) {
            debugLogger?.logInternalEvent(
                event = "remote_id_read_failed",
                source = "remote_id",
                fields = linkedMapOf(
                    "reason" to "send_failed",
                    "request_reason" to reason,
                    "failed_sub" to RemoteIdProtocol.SUB_REMOTE_ID_READ,
                ),
            )
            onStatus("RID READ failed: outbound queue unavailable")
            return false
        }
        debugLogger?.logTx(frame, source = "remote_id")
        synchronized(lock) {
            lastReadRequestMs = System.currentTimeMillis()
        }
        debugLogger?.logInternalEvent(
            event = "remote_id_read_requested",
            source = "remote_id",
            fields = linkedMapOf(
                "request_reason" to reason,
            ),
        )
        onStatus("RID READ queued ($reason)")
        return true
    }

    fun onBasicId(
        targetSystem: UByte,
        targetComponent: UByte,
        uasId: List<UByte>,
        idType: String? = null,
    ) {
        if (!acceptsTarget(targetSystem, targetComponent)) {
            return
        }
        val decoded = decodeOdidText(uasId)
        synchronized(lock) {
            if (decoded == selfId && idType == lastBasicIdType) {
                return
            }
            selfId = decoded
            lastBasicIdType = idType
        }
        debugLogger?.logInternalEvent(
            event = "remote_id_update_received",
            source = "remote_id",
            fields = linkedMapOf(
                "update_kind" to "basic_id",
                "self_id" to decoded,
                "id_type" to idType,
                "target_system" to targetSystem.toInt(),
                "target_component" to targetComponent.toInt(),
            ),
        )
        queueWrite(source = "basic_id")
    }

    fun onOperatorId(
        targetSystem: UByte,
        targetComponent: UByte,
        operatorId: String,
    ) {
        if (!acceptsTarget(targetSystem, targetComponent)) {
            return
        }
        val decoded = decodeOdidText(operatorId)
        synchronized(lock) {
            if (decoded == this.operatorId) {
                return
            }
            this.operatorId = decoded
        }
        debugLogger?.logInternalEvent(
            event = "remote_id_update_received",
            source = "remote_id",
            fields = linkedMapOf(
                "update_kind" to "operator_id",
                "operator_id" to decoded,
                "target_system" to targetSystem.toInt(),
                "target_component" to targetComponent.toInt(),
            ),
        )
        queueWrite(source = "operator_id")
    }

    private fun queueWrite(source: String) {
        val snapshot = synchronized(lock) {
            StateSnapshot(
                config = config,
                selfId = selfId,
                operatorId = operatorId,
                lastBasicIdType = lastBasicIdType,
            )
        }

        val config = snapshot.config
        if (config == null) {
            synchronized(lock) {
                pendingWrite = true
            }
            debugLogger?.logInternalEvent(
                event = "remote_id_write_skipped",
                source = "remote_id",
                fields = linkedMapOf(
                    "reason" to "missing_drone_config",
                    "update_source" to source,
                ),
            )
            onStatus("RID WRITE deferred: waiting for drone READ-back")
            return
        }

        if (snapshot.selfId.isBlank() && snapshot.operatorId.isBlank() && config.registryId.isBlank()) {
            debugLogger?.logInternalEvent(
                event = "remote_id_write_skipped",
                source = "remote_id",
                fields = linkedMapOf(
                    "reason" to "empty_identity",
                    "update_source" to source,
                ),
            )
            onStatus("RID WRITE skipped: no identity fields available")
            return
        }

        val frame = RemoteIdProtocol.buildRemoteIdWriteFrame(
            config = config,
            operatorId = snapshot.operatorId,
            selfId = snapshot.selfId,
        )
        if (sendFrame(frame)) {
            debugLogger?.logTx(frame, source = "remote_id")
            debugLogger?.logInternalEvent(
                event = "remote_id_write_queued",
                source = "remote_id",
                fields = linkedMapOf(
                    "update_source" to source,
                    "region_code" to config.regionCode,
                    "registry_code" to config.registryCode,
                    "product_type" to config.productType,
                    "registry_id" to config.registryId,
                    "operator_id" to snapshot.operatorId,
                    "self_id" to snapshot.selfId,
                    "basic_id_type" to snapshot.lastBasicIdType,
                ),
            )
            onStatus(
                "RID WRITE queued: self_id='${snapshot.selfId.ifBlank { "" }}' operator_id='${snapshot.operatorId.ifBlank { "" }}'"
            )
        } else {
            debugLogger?.logInternalEvent(
                event = "remote_id_write_failed",
                source = "remote_id",
                fields = linkedMapOf(
                    "update_source" to source,
                    "reason" to "send_failed",
                    "region_code" to config.regionCode,
                    "registry_id" to config.registryId,
                    "operator_id" to snapshot.operatorId,
                    "self_id" to snapshot.selfId,
                ),
            )
            onStatus("RID WRITE failed: outbound queue unavailable")
        }
    }

    private fun acceptsTarget(targetSystem: UByte, targetComponent: UByte): Boolean {
        if (targetSystem != 0.toUByte() && targetSystem != localSystemId) {
            return false
        }
        return targetComponent == 0.toUByte() ||
            targetComponent == localComponentId ||
            targetComponent == odidComponentId
    }

    private fun normalizeConfig(config: RemoteIdProtocol.Config): RemoteIdProtocol.Config =
        RemoteIdProtocol.Config(
            regionCode = sanitizeRegionCode(config.regionCode),
            registryCode = config.registryCode.trim(),
            productType = sanitizeProductType(config.productType),
            registryId = config.registryId.trim(),
        )

    private fun sanitizeRegionCode(value: String): String =
        value.trim().uppercase(Locale.US).ifBlank { "US" }

    private fun sanitizeProductType(value: Int): Int = value.coerceIn(0, 3)

    private fun decodeOdidText(value: List<UByte>): String {
        val bytes = ByteArray(value.size) { idx -> value[idx].toByte() }
        return decodeOdidText(bytes)
    }

    private fun decodeOdidText(value: String): String =
        value.substringBefore('\u0000').trim()

    private fun decodeOdidText(value: ByteArray): String =
        value.toString(Charsets.US_ASCII).substringBefore('\u0000').trim()

    private data class StateSnapshot(
        val config: RemoteIdProtocol.Config?,
        val selfId: String,
        val operatorId: String,
        val lastBasicIdType: String?,
    )
}
