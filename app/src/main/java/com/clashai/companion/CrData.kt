package com.aiplayer.companion

import android.content.Context
import org.json.JSONArray
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CrCard(val name: String, val cost: Int, val anywhere: Boolean, val units: List<String>)

class CrUnit(val name: String, val building: Boolean, val air: Boolean, val ground: Boolean, val target: String)

/** Card, unit and card-art data of the Clash Royale vision pipeline (exported from the Windows project). */
class CrData(ctx: Context) {
    val cards = HashMap<String, CrCard>()
    val units = ArrayList<CrUnit>()
    val artNames = ArrayList<String>()
    val artVectors: Array<FloatArray>

    init {
        val cj = JSONArray(readText(ctx, "crbot/cards.json"))
        for (i in 0 until cj.length()) {
            val o = cj.getJSONObject(i)
            val us = ArrayList<String>()
            val ua = o.getJSONArray("units")
            for (k in 0 until ua.length()) us.add(ua.getString(k))
            val c = CrCard(o.getString("name"), o.getInt("cost"), o.getBoolean("anywhere"), us)
            cards[c.name] = c
        }
        val uj = JSONArray(readText(ctx, "crbot/units.json"))
        for (i in 0 until uj.length()) {
            val o = uj.getJSONObject(i)
            val transport = o.optString("transport", "")
            units.add(
                CrUnit(
                    o.getString("name"),
                    o.optString("category", "") == "building",
                    transport == "air",
                    transport == "ground",
                    o.optString("target", "")
                )
            )
        }
        for (line in readText(ctx, "crbot/embed_names.txt").split("\n")) if (line.isNotBlank()) artNames.add(line.trim())
        val bytes = ctx.assets.open("crbot/embed_vectors.f32").use { it.readBytes() }
        val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val dim = fb.remaining() / artNames.size
        artVectors = Array(artNames.size) { FloatArray(dim) }
        for (i in artNames.indices) fb.get(artVectors[i])
    }

    /** The card an art name stands for (an evolution's art ends with _ev1); null for "blank" or an unknown art. */
    fun cardOfArt(art: String): CrCard? = cards[art.removeSuffix("_ev1")]

    private fun readText(ctx: Context, path: String): String =
        ctx.assets.open(path).use { String(it.readBytes(), Charsets.UTF_8) }
}
