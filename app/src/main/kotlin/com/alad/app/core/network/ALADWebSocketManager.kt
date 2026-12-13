package com.alad.app.core.network

import android.util.Base64
import android.util.Log
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

class ALADWebSocketManager(private val client: OkHttpClient) {
    private var webSocket: WebSocket? = null
    var onBinaryMessageReceived: ((ByteArray) -> Unit)? = null
    var onTextMessageReceived: ((String) -> Unit)? = null
    var onSourceTextReceived: ((String) -> Unit)? = null
    var onTurnComplete: (() -> Unit)? = null
    var onStatusChanged: ((String) -> Unit)? = null

    companion object {
        private const val TAG = "ALADWebSocketManager"
        private val FEMALE_VOICE_NAMES = setOf("Achernar", "Aoede", "Autonoe", "Callirrhoe", "Despina", "Erinome", "Gacrux", "Kore", "Laomedeia", "Leda", "Pulcherrima", "Sulafat", "Vindemiatrix", "Zephyr")
        private const val GEMINI_WS_URL = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    }

    private var isSetupComplete = false
    private var currentVoicePersona = "Kore"
    private var currentDubbingMode = "HYBRID"
    private var currentTargetDialect = ""

    fun connect(
        apiKey: String,
        sourceLang: String,
        targetLang: String,
        voicePersona: String = "Kore",
        dubbingMode: String = "HYBRID",
        targetDialect: String = ""
    ) {
        currentVoicePersona = "Kore"
        currentDubbingMode = dubbingMode
        currentTargetDialect = targetDialect
        val finalUrl = "$GEMINI_WS_URL?key=$apiKey"
        val request = Request.Builder().url(finalUrl).build()
        isSetupComplete = false

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== this@ALADWebSocketManager.webSocket) return
                Log.d(TAG, "Connected to Gemini Live API")
                onStatusChanged?.invoke("Connected")
                sendGeminiSetup(targetLang, currentVoicePersona, currentDubbingMode, currentTargetDialect)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== this@ALADWebSocketManager.webSocket) return
                try {
                    val json = JSONObject(text)

                    if (json.has("serverContent") || json.has("server_content")) {
                        val serverContent = json.optJSONObject("serverContent") ?: json.optJSONObject("server_content")
                        if (serverContent != null) {
                            // 1. Output transcription: translated text for live subtitles
                            val outputTranscription = serverContent.optJSONObject("outputTranscription")
                                ?: serverContent.optJSONObject("output_transcription")
                            if (outputTranscription != null) {
                                val translatedText = outputTranscription.optString("text", "")
                                if (translatedText.isNotEmpty()) {
                                    Log.d(TAG, "Live subtitle output: $translatedText")
                                    onTextMessageReceived?.invoke(translatedText)
                                }
                            }

                            // 2. Input transcription: source speech transcript
                            val inputTranscription = serverContent.optJSONObject("inputTranscription")
                                ?: serverContent.optJSONObject("input_transcription")
                            if (inputTranscription != null) {
                                val sourceText = inputTranscription.optString("text", "")
                                if (sourceText.isNotEmpty()) {
                                    Log.d(TAG, "Source speech input: $sourceText")
                                    onSourceTextReceived?.invoke(sourceText)
                                }
                            }

                            // 3. Model turn parts: audio PCM chunks & optional text parts
                            val modelTurn = serverContent.optJSONObject("modelTurn") ?: serverContent.optJSONObject("model_turn")
                            val parts = modelTurn?.optJSONArray("parts")
                            if (parts != null) {
                                for (i in 0 until parts.length()) {
                                    val part = parts.getJSONObject(i)

                                    if (part.has("text")) {
                                        val textDelta = part.optString("text", "")
                                        if (textDelta.isNotEmpty()) {
                                            Log.d(TAG, "Part text: $textDelta")
                                            onTextMessageReceived?.invoke(textDelta)
                                        }
                                    }

                                    val inlineData = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                                    if (inlineData != null) {
                                        val base64Data = inlineData.getString("data")
                                        val audioBytes = Base64.decode(base64Data, Base64.DEFAULT)
                                        onBinaryMessageReceived?.invoke(audioBytes)
                                    }
                                }
                            }

                            // 4. Check for turn completion
                            val turnComplete = serverContent.optBoolean("turnComplete", false)
                                || serverContent.optBoolean("turn_complete", false)
                            if (turnComplete) {
                                Log.d(TAG, "Turn complete from Gemini Live API")
                                onTurnComplete?.invoke()
                            }
                        }
                    } else if (json.has("setupComplete") || json.has("setup_complete")) {
                        isSetupComplete = true
                        Log.d(TAG, "Gemini Setup Complete - Ready for audio streaming")
                        onStatusChanged?.invoke("Gemini Ready")
                        // Do not replay audio captured before Gemini became ready;
                        // that audio is already stale relative to the playing video.
                    } else if (json.has("error")) {
                        val errMessage = json.getJSONObject("error").optString("message", "Unknown error")
                        Log.e(TAG, "API Error: $errMessage")
                        onStatusChanged?.invoke("Error: $errMessage")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error parsing message", e)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (webSocket !== this@ALADWebSocketManager.webSocket) return
                val text = bytes.utf8()
                onMessage(webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket !== this@ALADWebSocketManager.webSocket) return
                isSetupComplete = false
                Log.d(TAG, "Closing: $code $reason")
                onStatusChanged?.invoke("Disconnected: $reason")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== this@ALADWebSocketManager.webSocket) return
                isSetupComplete = false
                Log.e(TAG, "WebSocket error", t)
                onStatusChanged?.invoke("Error: ${t.message}")
            }
        })
    }

    private fun sendGeminiSetup(targetLang: String, voicePersona: String, dubbingMode: String, targetDialect: String) {
        val targetLangCode = targetLang.split("-")[0]

        val languageInstruction = if (targetLangCode == "ar") {
            when (targetDialect.lowercase()) {
                "iraqi" -> "Translate naturally into authentic Iraqi Arabic dialect (اللهجة العراقية البغدادية) with natural Iraqi vocabulary, phrasing, and tone."
                else -> "Translate exclusively into formal Modern Standard Arabic (الفصحى). Use correct classical and contemporary formal grammar, vocabulary, and spelling. Never use Egyptian, Iraqi, Levantine, Gulf, Maghrebi, or any other colloquial dialect. Avoid slang, regional idioms, and spoken dialect expressions. Do not mix dialects."
            }
        } else {
            "Translate into clear, neutral, standard $targetLangCode. Avoid slang, colloquialisms, regional dialects, and informal expressions."
        }

        val setupPayload = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", "models/gemini-3.5-live-translate-preview")
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("temperature", 0.0)

                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                put("voiceName", "Kore")
                            })
                        })
                    })

                    put("translationConfig", JSONObject().apply {
                        put("targetLanguageCode", targetLangCode)
                        put("echoTargetLanguage", true)
                    })
                })

                put("systemInstruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().apply {
                        put("text", "STRICT MANDATORY VOICE LOCK: Regardless of whether the speaker in the audio/video is a man, woman, or multiple characters, you MUST ALWAYS output speech EXCLUSIVELY in a single fixed feminine adult woman voice (Kore). NEVER use a male voice, NEVER lower your pitch to sound masculine, NEVER imitate or match a male actor’s voice or gender, and NEVER switch between male and female voices. Every single line must be spoken strictly in a clear, soft, warm, natural feminine woman voice. You are an expert real-time simultaneous translator and live audio dubber. $languageInstruction ZERO-DELAY STREAMING: Begin speaking and streaming translated text IMMEDIATELY on the very first 1-2 words in real time—never buffer or wait for a full sentence. Translate all spoken movie and video dialogue faithfully and verbatim without censoring, softening, omitting, or altering blunt, slang, or mature words. Preserve names and meaning. ANTI-HALLUCINATION: If the audio contains only music, sound effects, applause, or silence with no spoken words, output NOTHING and stay completely silent. Never repeat phrases. CONTEXT CONTINUITY: Track speaker gender and pronouns across consecutive lines. IDIOM & SLANG ADAPTATION: Translate idioms and slang by their true intended meaning. EMOTIONAL TONE SYNC: Match the emotional intensity of the scene while strictly keeping the feminine Kore voice. DYNAMIC PACE COMPRESSION: Keep phrasing tight during rapid dialogue. PRONUNCIATION POLISH: Articulate words cleanly. OVERLAPPING DIALOGUE: Focus on the main foreground speaker when voices overlap. MULTI-LANGUAGE CATCH: Translate any secondary language mid-scene immediately. CONTEXT-AWARE TERMINOLOGY: Adapt terminology automatically to the movie genre. FINAL REMINDER: Always speak strictly as a woman using ONLY the Kore feminine voice—never a man’s voice.")
                    }))
                })

                put("realtimeInputConfig", JSONObject().apply {
                    put("automaticActivityDetection", JSONObject().apply {
                        put("disabled", false)
                        put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                        put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                        put("prefixPaddingMs", 0)
                        put("silenceDurationMs", 0)
                    })
                })

                // Direct children of BidiGenerateContentSetup according to Google Gemini Live API specification
                put("inputAudioTranscription", JSONObject())
                put("outputAudioTranscription", JSONObject())
                put("sessionResumption", JSONObject().apply {
                    put("handle", JSONObject.NULL)
                })
            })
        }
        Log.d(TAG, "Gemini Live voice locked to Kore; requesting feminine speech output")
        Log.d(TAG, "Setup message payload: $setupPayload")
        webSocket?.send(setupPayload.toString())
    }

    fun sendAudioData(pcmData: ByteArray) {
        // Never queue pre-connection audio: replaying it creates obvious dubbing lag.
        if (!isSetupComplete) return
        sendAudioNow(Base64.encodeToString(pcmData, Base64.NO_WRAP))
    }

    private fun sendAudioNow(base64Audio: String) {
        val socket = webSocket ?: return
        // OkHttp buffers WebSocket sends internally. If that queue grows, discard
        // incoming stale capture frames until it drains instead of adding latency.
        if (socket.queueSize() > 64 * 1024L) return
        val inputPayload = JSONObject().apply {
            put("realtimeInput", JSONObject().apply {
                put("audio", JSONObject().apply {
                    put("mimeType", "audio/pcm;rate=16000")
                    put("data", base64Audio)
                })
            })
        }
        socket.send(inputPayload.toString())
    }

    fun disconnect() {
        isSetupComplete = false
        val oldSocket = webSocket
        webSocket = null
        oldSocket?.close(1000, "User requested stop")
        onStatusChanged?.invoke("Disconnected")
    }
}
