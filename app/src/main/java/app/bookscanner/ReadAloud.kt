package app.bookscanner

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import app.bookscanner.processing.OcrScript
import java.util.Locale

/**
 * 文字朗读（V-11）：使用手机系统的文字转语音引擎，从某页起连续朗读后续各页。
 * 优先选不需要联网的本机语音；本应用自身没有网络权限。
 */
class ReadAloud(context: Context, private val onState: (String?) -> Unit) {

    private var ready = false
    private var pending: (() -> Unit)? = null
    private val tts = TextToSpeech(context.applicationContext) { status ->
        ready = status == TextToSpeech.SUCCESS
        if (ready) pending?.invoke() else onState("本机没有可用的朗读引擎，请在系统设置中安装文字转语音")
        pending = null
    }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) = onState("正在朗读第 $utteranceId 页 · 点「更多 → 停止朗读」")
            override fun onDone(utteranceId: String) {
                if (!tts.isSpeaking) onState(null)
            }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String) = onState(null)
            override fun onError(utteranceId: String, errorCode: Int) = onState(null)
        })
    }

    val speaking: Boolean get() = ready && tts.isSpeaking

    /** 朗读若干页：(页码, 文字)。会打断正在进行的朗读。 */
    fun speak(pages: List<Pair<Int, String>>, script: OcrScript) {
        val job = {
            tts.stop()
            pickVoice(locale(script))
            var queued = 0
            for ((number, text) in pages) {
                for (chunk in chunks(text)) {
                    tts.speak(chunk, TextToSpeech.QUEUE_ADD, null, number.toString())
                    queued++
                }
            }
            if (queued == 0) onState(null)
        }
        if (ready) job() else pending = job
    }

    fun stop() {
        if (ready) tts.stop()
        onState(null)
    }

    fun shutdown() = tts.shutdown()

    private fun locale(script: OcrScript): Locale = when (script) {
        OcrScript.CHINESE -> Locale.SIMPLIFIED_CHINESE
        OcrScript.LATIN -> Locale.getDefault().takeIf { it.language != "zh" } ?: Locale.US
        OcrScript.JAPANESE -> Locale.JAPANESE
        OcrScript.KOREAN -> Locale.KOREAN
        OcrScript.DEVANAGARI -> Locale("hi", "IN")
    }

    /** 选该语言下不需要联网的语音；没有就用引擎默认。 */
    private fun pickVoice(locale: Locale) {
        tts.setLanguage(locale)
        val offline = runCatching {
            tts.voices?.filter { it.locale.language == locale.language && !it.isNetworkConnectionRequired }
                ?.maxByOrNull { it.quality }
        }.getOrNull()
        if (offline != null) tts.setVoice(offline)
    }

    companion object {
        /** 引擎对单次朗读长度有限制，按段落和句号切成不超过 max 字的片段。 */
        fun chunks(text: String, max: Int = 1000): List<String> {
            val out = ArrayList<String>()
            for (para in text.split(Regex("\n\\s*\n"))) {
                var rest = para.replace(Regex("\\s*\n\\s*"), " ").trim()
                while (rest.length > max) {
                    val cut = rest.lastIndexOfAny(charArrayOf('。', '！', '？', '.', '!', '?', '；', ';'), max - 1)
                    val at = if (cut >= max / 2) cut + 1 else max
                    out.add(rest.substring(0, at).trim())
                    rest = rest.substring(at).trim()
                }
                if (rest.isNotEmpty()) out.add(rest)
            }
            return out
        }
    }
}
