package com.atomlink.aoabridge.mavlink

/**
 * Embedded MAVLink Camera Definition XML for the Atom 2 camera.
 *
 * Declares the supported parameter set so QGC renders a camera-settings UI
 * with dropdowns for ISO and shutter speed.  QGC fetches this XML via MAVFTP
 * when CAMERA_INFORMATION.camDefinitionUri points at it.
 *
 * Parameter identities (param_index in PARAM_EXT_VALUE) are assigned
 * sequentially starting at 0 so they stay stable across runtime changes.
 *
 * Ref: https://mavlink.io/en/services/camera_def.html
 */
object CameraDefinition {

    /** Single-host URL for QGC — matches what we set in CAMERA_INFORMATION. */
    const val MAVFTP_URI = "mftp:///camdef.xml"

    /**
     * Parameter names that we expose to QGC via PARAM_EXT.
     *
     * These MUST match the [param name] attributes in the XML and be listed
     * in the same order (param_index 0..N-1).
     */
    val PARAM_NAMES: List<String> = listOf(
        "CAM_ISO",
        "CAM_SHUTTERSPD",
    )

    val PARAM_INDEX_BY_NAME: Map<String, Int> = PARAM_NAMES.withIndex().associate { (i, n) -> n to i }

    /** Cached UTF-8 bytes so MAVFTP can serve without re-encoding every READ. */
    val XML_BYTES: ByteArray = XML_STRING.toByteArray(Charsets.UTF_8)

    // ── Static XML ────────────────────────────────────────────────────────

    private const val XML_STRING = """<?xml version="1.0" encoding="UTF-8"?>
<mavlinkcamera>
  <definition version="1">
    <model>Atom2 Camera</model>
    <vendor>Potensic</vendor>
  </definition>
  <parameters>
    <!-- param_index 0 -->
      <parameter name="CAM_ISO" type="uint32" default="100">
        <description>Sensor ISO sensitivity</description>
        <options>
          <option name="100"  value="100" />
          <option name="200"  value="200" />
          <option name="400"  value="400" />
          <option name="800"  value="800" />
          <option name="1600" value="1600" />
          <option name="3200" value="3200" />
          <option name="6400" value="6400" />
        </options>
      </parameter>
      <!-- param_index 1 -->
      <parameter name="CAM_SHUTTERSPD" type="float" default="0.001">
        <description>Shutter speed in seconds (0.0 = auto)</description>
        <options>
          <option name="1/6400" value="0.00015625" />
          <option name="1/5000" value="0.0002" />
          <option name="1/4000" value="0.00025" />
          <option name="1/3200" value="0.0003125" />
          <option name="1/2500" value="0.0004" />
          <option name="1/2000" value="0.0005" />
          <option name="1/1600" value="0.000625" />
          <option name="1/1250" value="0.0008" />
          <option name="1/1000" value="0.001" />
          <option name="1/800"  value="0.00125" />
          <option name="1/640"  value="0.0015625" />
          <option name="1/500"  value="0.002" />
          <option name="1/400"  value="0.0025" />
          <option name="1/320"  value="0.003125" />
          <option name="1/240"  value="0.0041667" />
          <option name="1/200"  value="0.005" />
          <option name="1/160"  value="0.00625" />
          <option name="1/120"  value="0.0083333" />
          <option name="1/100"  value="0.01" />
          <option name="1/80"   value="0.0125" />
          <option name="1/60"   value="0.016667" />
          <option name="1/50"   value="0.02" />
          <option name="1/40"   value="0.025" />
          <option name="1/30"   value="0.033333" />
          <option name="1/24"   value="0.041667" />
          <option name="1/20"   value="0.05" />
          <option name="1/15"   value="0.066667" />
          <option name="1/12.5" value="0.08" />
          <option name="1/10"   value="0.1" />
          <option name="1/8"    value="0.125" />
          <option name="1/6.25" value="0.16" />
          <option name="1/5"    value="0.2" />
          <option name="1/4"    value="0.25" />
          <option name="1/3"    value="0.33333" />
          <option name="1/2.5"  value="0.4" />
          <option name="1/2"    value="0.5" />
          <option name="1/1.67" value="0.6" />
          <option name="1/1.25" value="0.8" />
          <option name="1s"     value="1.0" />
          <option name="1.3s"   value="1.3" />
          <option name="1.6s"   value="1.6" />
          <option name="2s"     value="2.0" />
          <option name="2.5s"   value="2.5" />
          <option name="3s"     value="3.0" />
          <option name="3.2s"   value="3.2" />
          <option name="4s"     value="4.0" />
          <option name="5s"     value="5.0" />
          <option name="6s"     value="6.0" />
          <option name="7s"     value="7.0" />
          <option name="8s"     value="8.0" />
        </options>
      </parameter>
  </parameters>
</mavlinkcamera>
"""
}
