package app.jaxman.voicechanger

import org.json.JSONArray
import org.json.JSONObject

/** Methods the JS sheet calls. Everything goes in and out as plain values or JSON text. */
object Bridge {
    private fun num(args: Any?, i: Int): Float = ((args as? List<*>)?.getOrNull(i) as? Number)?.toFloat() ?: 0f
    private fun int(args: Any?, i: Int): Int = ((args as? List<*>)?.getOrNull(i) as? Number)?.toInt() ?: 0
    private fun str(args: Any?, i: Int): String = (args as? List<*>)?.getOrNull(i)?.toString() ?: ""
    private fun bool(args: Any?, i: Int): Boolean = (args as? List<*>)?.getOrNull(i) == true

    /** Everything the sheet needs to draw itself. */
    fun state(): String {
        val s = VoicePanel.state
        val act = VoicePanel.attachedActivity()
        val voices = JSONArray()
        PRESETS.forEach { voices.put(it.label) }
        val presets = JSONArray()
        if (act != null) CustomPresets.load(act).forEach { c ->
            presets.put(JSONObject().put("name", c.name).put("active", CustomPresets.same(c.state, s)))
        }
        return JSONObject()
            .put("preset", s.preset)
            .put("title", if (s.preset == 0) "Normal voice" else s.base.label)
            .put("extras", s.extrasText())
            .put("pitchTweak", s.pitchTweak.toDouble())
            .put("formantTweak", s.formantTweak.toDouble())
            .put("distortion", s.distortion.toDouble())
            .put("volume", s.volume.toDouble())
            .put("robot", s.robot)
            .put("baseRobot", s.base.robot)
            .put("monitor", Monitor.on)
            .put("voices", voices)
            .put("main", JSONArray(MAIN_DIAL.map { it.first }))
            .put("more", JSONArray(MORE_DIAL.map { it.first }))
            .put("presets", presets)
            .put("music", JSONObject()
                .put("state", MusicPlayer.state.name)
                .put("title", MusicPlayer.title)
                .put("positionMs", MusicPlayer.positionMs)
                .put("durationMs", MusicPlayer.durationMs)
                .put("volume", MusicPlayer.volume.toDouble())
                .put("error", MusicPlayer.error ?: ""))
            .toString()
    }

    fun setPreset(args: Any?) = VoicePanel.update(VoicePanel.state.copy(preset = int(args, 0).coerceIn(0, PRESETS.size - 1)))

    fun setTweak(args: Any?) {
        val s = VoicePanel.state
        val v = num(args, 1)
        VoicePanel.update(
            when (str(args, 0)) {
                "pitch" -> s.copy(pitchTweak = v.coerceIn(-12f, 12f))
                "formant" -> s.copy(formantTweak = v.coerceIn(-40f, 40f))
                "distortion" -> s.copy(distortion = v.coerceIn(0f, 1f))
                "volume" -> s.copy(volume = v.coerceIn(0f, 2f))
                "robot" -> s.copy(robot = bool(args, 1))
                else -> s
            },
        )
    }

    fun reset() = VoicePanel.update(VoiceState())

    /** Returns "" on success, or a message explaining why it couldn't turn on. */
    fun setMonitor(args: Any?): String {
        val act = VoicePanel.attachedActivity() ?: return "Discord isn't ready yet"
        return if (Monitor.setOn(act, bool(args, 0))) "" else "Connect headphones first, so your voice doesn't echo into the call."
    }

    fun music(args: Any?): String {
        when (str(args, 0)) {
            "pick" -> if (!VoicePanel.pickSong()) return "Couldn't open the file picker"
            "pause" -> MusicPlayer.togglePause()
            "stop" -> MusicPlayer.stop()
            "volume" -> MusicPlayer.setVolume(num(args, 1))
        }
        return ""
    }

    fun presets(args: Any?): String {
        val act = VoicePanel.attachedActivity() ?: return "Discord isn't ready yet"
        val list = CustomPresets.load(act)
        val i = int(args, 1)
        when (str(args, 0)) {
            "apply" -> list.getOrNull(i)?.let { VoicePanel.update(it.state) }
            "delete" -> if (i in list.indices) { list.removeAt(i); CustomPresets.save(act, list) }
            "share" -> return list.getOrNull(i)?.let { ShareCode.encode(it) } ?: ""
            "save" -> {
                val name = str(args, 1).trim().take(16).ifEmpty { "Preset ${list.size + 1}" }
                list.removeAll { it.name.equals(name, ignoreCase = true) }
                if (list.size >= CustomPresets.MAX) return "error:You can save up to ${CustomPresets.MAX} presets. Hold one to delete it."
                list += CustomPreset(name, VoicePanel.state)
                CustomPresets.save(act, list)
                return name
            }
            "import" -> {
                val p = ShareCode.decode(str(args, 1)) ?: return "error:That's not a voice code. It should start with VC1."
                list.removeAll { it.name.equals(p.name, ignoreCase = true) }
                if (list.size >= CustomPresets.MAX) return "error:You can save up to ${CustomPresets.MAX} presets. Hold one to delete it."
                list += p
                CustomPresets.save(act, list)
                VoicePanel.update(p.state)
                return p.name
            }
        }
        return ""
    }
}
