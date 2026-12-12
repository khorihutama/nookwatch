package id.nookwatch.camera.support

import org.json.JSONObject

/** Key set of a JSON object, via the API that android.jar also declares. */
fun JSONObject.keyNames(): Set<String> = keys().asSequence().toSet()
