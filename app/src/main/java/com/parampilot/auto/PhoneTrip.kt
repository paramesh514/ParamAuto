package com.parampilot.auto

import org.json.JSONArray
import org.json.JSONObject

/** StarPilot phone-trip payload: phone sends full route, comma guides offline. */
object PhoneTrip {
    fun payload(route: RouteOption, dest: NavDestination, revision: String?): JSONObject {
        val coords = JSONArray()
        // Cap size (256 KB server limit): decimate to <=4000 pts,
        // round to 6dp, append destination so route end == dest.
        val pts = route.points
        val stride = maxOf(1, pts.size / 4000)
        var i = 0
        while (i < pts.size) {
            val pt = pts[i]
            coords.put(JSONArray()
                .put(Math.round(pt.longitude * 1e6) / 1e6)
                .put(Math.round(pt.latitude * 1e6) / 1e6))
            i += stride
        }
        coords.put(JSONArray().put(dest.longitude).put(dest.latitude))
        val steps = JSONArray()
        val srcSteps = route.steps.ifEmpty {
            listOf(RouteStep(distanceM = route.distanceMiles * 1609.344,
                durationSec = route.durationMin * 60.0, instruction = dest.name))
        }
        srcSteps.forEach { s ->
            steps.put(JSONObject()
                .put("distance", s.distanceM)
                .put("duration", s.durationSec)
                .put("maneuver", JSONObject()
                    .put("type", s.maneuverType.ifBlank { "turn" })
                    .put("modifier", s.maneuverModifier.ifBlank { "straight" })
                    .put("instruction", s.instruction.ifBlank { s.street })))
        }
        val routeJson = JSONObject()
            .put("geometry", JSONObject().put("type", "LineString").put("coordinates", coords))
            .put("legs", JSONArray().put(JSONObject().put("steps", steps)))
            .put("distance", route.distanceMiles * 1609.344)
            .put("duration", route.durationMin * 60.0)
        return JSONObject()
            .put("revision", revision ?: "")
            .put("destination", JSONObject()
                .put("name", dest.name)
                .put("latitude", dest.latitude)
                .put("longitude", dest.longitude))
            .put("phoneRoute", JSONObject().put("version", 1).put("route", routeJson))
    }
}
