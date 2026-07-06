package com.atomlink.aoabridge.mavlink

/**
 * Embedded MAVLink Camera Definition XML for the Atom 2 camera.
 *
 * Declares the supported parameter set so QGC renders a camera-settings UI
 * with dropdowns for ISO, shutter speed, and photo aspect ratio. QGC fetches
 * this XML via MAVFTP when CAMERA_INFORMATION.camDefinitionUri points at it.
 *
 * Parameter identities (param_index in PARAM_EXT_VALUE) are assigned
 * sequentially starting at 0 so they stay stable across runtime changes.
 *
 * Ref: https://mavlink.io/en/services/camera_def.html
 */
object CameraDefinition {

    /** Single-host URL for QGC — matches what we set in CAMERA_INFORMATION. */
    const val MAVFTP_URI = "mftp:///camdef.xml"

    /** Bump when XML structure/options change so QGC knows to refresh. */
    const val DEFINITION_VERSION = 2

    /**
     * Parameter names that we expose to QGC via PARAM_EXT.
     *
     * These MUST match the [param name] attributes in the XML and be listed
     * in the same order (param_index 0..N-1).
     */
    val PARAM_NAMES: List<String> = listOf(
        "CAM_ISO",
        "CAM_SHUTTERSPD",
        "CAM_PHOTORATIO",
        "CAM_VIDEORES",
    )

    val PARAM_INDEX_BY_NAME: Map<String, Int> = PARAM_NAMES.withIndex().associate { (i, n) -> n to i }

    /** Cached UTF-8 bytes so MAVFTP can serve without re-encoding every READ. */
    val XML_BYTES: ByteArray = XML_STRING.toByteArray(Charsets.UTF_8)

    // ── Static XML ────────────────────────────────────────────────────────

    private const val XML_STRING = """<?xml version="1.0" encoding="UTF-8"?>
<mavlinkcamera>
  <definition version="2">
    <model>Atom2 Camera</model>
    <vendor>Potensic</vendor>
  </definition>
  <parameters>
    <!-- param_index 0 -->
      <parameter name="CAM_ISO" type="string" default="100">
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
      <parameter name="CAM_SHUTTERSPD" type="string" default="1/1000">
        <description>Shutter speed</description>
        <options>
          <option name="1/6400" value="1/6400" />
          <option name="1/5000" value="1/5000" />
          <option name="1/4000" value="1/4000" />
          <option name="1/3200" value="1/3200" />
          <option name="1/2500" value="1/2500" />
          <option name="1/2000" value="1/2000" />
          <option name="1/1600" value="1/1600" />
          <option name="1/1250" value="1/1250" />
          <option name="1/1000" value="1/1000" />
          <option name="1/800"  value="1/800" />
          <option name="1/640"  value="1/640" />
          <option name="1/500"  value="1/500" />
          <option name="1/400"  value="1/400" />
          <option name="1/320"  value="1/320" />
          <option name="1/240"  value="1/240" />
          <option name="1/200"  value="1/200" />
          <option name="1/160"  value="1/160" />
          <option name="1/120"  value="1/120" />
          <option name="1/100"  value="1/100" />
          <option name="1/80"   value="1/80" />
          <option name="1/60"   value="1/60" />
          <option name="1/50"   value="1/50" />
          <option name="1/40"   value="1/40" />
          <option name="1/30"   value="1/30" />
          <option name="1/24"   value="1/24" />
          <option name="1/20"   value="1/20" />
          <option name="1/15"   value="1/15" />
          <option name="1/12.5" value="1/12.5" />
          <option name="1/10"   value="1/10" />
          <option name="1/8"    value="1/8" />
          <option name="1/6.25" value="1/6.25" />
          <option name="1/5"    value="1/5" />
          <option name="1/4"    value="1/4" />
          <option name="1/3"    value="1/3" />
          <option name="1/2.5"  value="1/2.5" />
          <option name="1/2"    value="1/2" />
          <option name="1/1.67" value="1/1.67" />
          <option name="1/1.25" value="1/1.25" />
          <option name="1s"     value="1" />
          <option name="1.3s"   value="1.3" />
          <option name="1.6s"   value="1.6" />
          <option name="2s"     value="2" />
          <option name="2.5s"   value="2.5" />
          <option name="3s"     value="3" />
          <option name="3.2s"   value="3.2" />
          <option name="4s"     value="4" />
          <option name="5s"     value="5" />
          <option name="6s"     value="6" />
          <option name="7s"     value="7" />
          <option name="8s"     value="8" />
        </options>
      </parameter>
      <!-- param_index 2 -->
      <parameter name="CAM_PHOTORATIO" type="string" default="16:9">
        <description>Photo aspect ratio</description>
        <options>
          <option name="16:9" value="16:9" />
          <option name="4:3"  value="4:3" />
          <option name="9:16" value="9:16" />
        </options>
      </parameter>
      <!-- param_index 3 -->
      <parameter name="CAM_VIDEORES" type="string" default="4K 30fps">
        <description>Video recording resolution</description>
        <options>
          <option name="4K 30fps" value="4K 30fps" />
          <option name="2.7K 30fps" value="2.7K 30fps" />
          <option name="1080p 60fps" value="1080p 60fps" />
          <option name="1080p 30fps" value="1080p 30fps" />
          <option name="1080p 30fps 9:16" value="1080p 30fps 9:16" />
          <option name="1440p 30fps 4:3" value="1440p 30fps 4:3" />
        </options>
      </parameter>
  </parameters>
</mavlinkcamera>
"""
}
