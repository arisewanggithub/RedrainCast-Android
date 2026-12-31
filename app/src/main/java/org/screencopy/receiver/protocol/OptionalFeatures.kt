package org.screencopy.receiver.protocol

import org.json.JSONArray
import org.json.JSONObject

object OptionalFeatureProtocol {
    const val MAXIMUM_BYTES = 2048

    fun supported(root: JSONObject): Set<String> {
        if (!root.has("optionalFeatures")) return emptySet()
        val value = root.obj("optionalFeatures")
        protocolRequire(StrictJson.encodedSize(value) <= MAXIMUM_BYTES,
            "optionalFeatures exceeds 2048 UTF-8 bytes")
        val keys = value.keys().asSequence().toList()
        protocolRequire(keys.size <= 16 && keys.all(::validName),
            "Invalid optionalFeatures members")
        val version = value.integer("version")
        protocolRequire(version > 0, "optionalFeatures.version must be positive")
        val supported = value.array("supported")
        protocolRequire(supported.length() <= 16, "Too many optional feature names")
        val names = LinkedHashSet<String>()
        repeat(supported.length()) {
            val name = supported.opt(it)
            protocolRequire(name is String && validName(name) && names.add(name),
                "Invalid or duplicate optional feature name")
        }
        return if (version == 1) names.toSet() else emptySet()
    }

    fun intersect(root: JSONObject, understood: Set<String>): Set<String> =
        supported(root).intersect(understood)

    fun apply(root: JSONObject, supported: Set<String>): JSONObject = root.apply {
        if (supported.isEmpty()) {
            remove("optionalFeatures")
            return@apply
        }
        val value = JSONObject().put("version", 1)
            .put("supported", JSONArray(supported.sorted()))
        OptionalFeatureProtocol.supported(JSONObject().put("optionalFeatures", value))
        put("optionalFeatures", value)
    }

    private fun validName(name: String): Boolean =
        name.length in 1..64 && name.none(Char::isISOControl)
}
