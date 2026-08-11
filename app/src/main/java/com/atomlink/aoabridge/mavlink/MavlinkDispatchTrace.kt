package com.atomlink.aoabridge.mavlink

/**
 * Per-dispatch scratch record captured at the [MavlinkUdpServer] boundary and
 * emitted as a single `mavlink_command_dispatched` JSONL record.
 *
 * See atom_docs/docs/plans/2026-08-11-mavlink-dispatch-trace-and-analyzer.md.
 *
 * Populated synchronously under [MavlinkUdpServer]'s lock during a single
 * inbound frame's dispatch. Not thread-safe on its own; the server owns
 * lifetime.
 */
internal class DispatchTrace(
    val tsSeconds: Double,
    val messageType: String,
    val msgId: Long?,
    /** Only populated for CommandLong / CommandInt inbound frames. */
    val cmd: Int?,
    val cmdName: String?,
    val targetSystem: Int?,
    val targetComponent: Int?,
    val srcSystem: Int,
    val srcComponent: Int,
    /** Wire MAVLink sequence byte from the inbound frame. */
    val sequence: Int?,
) {
    /** Set to true iff `handleBuiltinFrameLocked` returned true. */
    var consumedByBuiltin: Boolean = false

    /**
     * Every COMMAND_ACK emitted while this trace was current.
     *
     * Populated by both the builtin path ([MavlinkUdpServer.sendCommandAckLocked])
     * and the mission-handler fallback path (which flows through the same
     * function via `MissionMavlinkResponder.sendCommandAck`).
     */
    val commandAcks: MutableList<CommandAckRecord> = mutableListOf()

    /**
     * Every MISSION_ACK emitted while this trace was current. Only mission
     * upload flows populate this.
     */
    val missionAcks: MutableList<MissionAckRecord> = mutableListOf()

    /**
     * Potensic frame `source` tags emitted via [MavlinkUdpServer]'s
     * `sendPotensicFrame` while this trace was current. Only reflects
     * builtin-layer emissions; frames sent by `WaypointUploader` in the
     * fallback path are recorded separately in `mission-*.jsonl`.
     */
    val potensicFrames: MutableList<String> = mutableListOf()
}

internal data class CommandAckRecord(
    val cmd: Int,
    val cmdName: String,
    val result: String,
    val srcComponent: Int,
)

internal data class MissionAckRecord(
    val result: String,
    val missionType: String,
    val srcComponent: Int,
)
