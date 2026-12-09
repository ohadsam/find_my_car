package com.ohadsam.findmycar

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only provider for the owner's ClockWise app: where each vehicle is parked right now. Guarded by the custom permission
 * [PERMISSION] (dangerous: the user allows it once in ClockWise); the data is the same `vehicles_json` mirror the widgets read, so it needs
 * no WebView and works while the app is closed. `call("parkings")` returns a Bundle whose `json` is an array of
 * `{id, name, icon, address, lat, lng, timestamp}` for the vehicles that have a parking. Contract: CLAUDE.md "ClockWise provider".
 */
class ParkingProvider : ContentProvider() {
    companion object {
        const val PERMISSION = "com.ohadsam.findmycar.permission.READ_PARKING"

        /** Pure: the mirror JSON -> the public JSON (only parked vehicles, only the fields ClockWise needs). Never throws. */
        fun publicJson(mirror: String): String {
            val out = JSONArray()
            try {
                val arr = JSONArray(mirror)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (!o.optBoolean("hasParking", false)) continue
                    out.put(JSONObject().apply {
                        put("id", o.optString("id", ""))
                        put("name", o.optString("name", ""))
                        put("icon", o.optString("icon", "\uD83D\uDE97"))
                        put("address", o.optString("address", ""))
                        if (!o.isNull("lat") && !o.isNull("lng")) { put("lat", o.optDouble("lat")); put("lng", o.optDouble("lng")) }
                        if (!o.isNull("timestamp")) put("timestamp", o.optString("timestamp", ""))
                    })
                }
            } catch (_: Exception) { /* a corrupt mirror reads as "nothing parked" */ }
            return out.toString()
        }
    }

    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (method != "parkings") return null
        // the manifest already requires the permission; checked again so a manifest slip can never open this to everyone
        if (ctx.checkCallingPermission(PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED) return null
        val mirror = ctx.getSharedPreferences(WidgetDataPlugin.PREFS, android.content.Context.MODE_PRIVATE)
            .getString(WidgetDataPlugin.KEY_VEHICLES_JSON, "[]") ?: "[]"
        return Bundle().apply { putString("json", publicJson(mirror)) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
