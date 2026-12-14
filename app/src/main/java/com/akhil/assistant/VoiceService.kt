package com.akhil.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.Locale

class VoiceService : Service() {

    private var speechRecognizer: SpeechRecognizer? = null
    private var textToSpeech: TextToSpeech? = null

    private val handler = Handler(Looper.getMainLooper())

    private var isStopping = false
    private var isListening = false
    private var ttsReady = false
    private var pendingSpeech: String? = null

    private data class ContactMatch(val name: String, val number: String)
    private var pendingContactMatches: List<ContactMatch>? = null

    companion object {
        private const val CHANNEL_ID = "akhil_voice"
        private const val NOTIFICATION_ID = 1001
        private const val RESTART_DELAY_MS = 1000L
    }

    override fun onCreate() {
        super.onCreate()

        createNotificationChannel()

        startForeground(
            NOTIFICATION_ID,
            buildNotification("AKHIL Assistant is starting")
        )

        initializeSpeech()
    }

    private fun initializeSpeech() {
        textToSpeech = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val result = textToSpeech?.setLanguage(Locale.US)

                if (result != TextToSpeech.LANG_MISSING_DATA &&
                    result != TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    ttsReady = true

                    textToSpeech?.setSpeechRate(1.0f)
                    textToSpeech?.setPitch(1.0f)

                    pendingSpeech?.let {
                        pendingSpeech = null
                        speak(it)
                    }
                } else {
                    updateNotification("English voice is unavailable")
                }
            } else {
                updateNotification("Speech engine failed to start")
            }
        }
    }

    private fun speak(message: String) {
        if (isStopping) return

        if (!ttsReady) {
            pendingSpeech = message
            return
        }

        textToSpeech?.speak(
            message,
            TextToSpeech.QUEUE_FLUSH,
            null,
            "AKHIL_REPLY"
        )
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        isStopping = false
        startSpeechRecognition()
        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "AKHIL Voice Assistant",
                NotificationManager.IMPORTANCE_LOW
            )

            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("AKHIL Assistant")
            .setContentText(message)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun startSpeechRecognition() {
        if (isStopping) return

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            updateNotification("Speech recognition is unavailable")
            return
        }

        try {
            if (speechRecognizer == null) {
                speechRecognizer =
                    SpeechRecognizer.createSpeechRecognizer(this)

                speechRecognizer?.setRecognitionListener(
                    object : RecognitionListener {

                        override fun onReadyForSpeech(params: Bundle?) {
                            updateNotification("Listening. Say a command.")
                        }

                        override fun onBeginningOfSpeech() {
                            updateNotification("I heard you. Processing.")
                        }

                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {}

                        override fun onError(error: Int) {
                            isListening = false
                            updateNotification(recognitionErrorMessage(error))
                            restartListening()
                        }

                        override fun onResults(results: Bundle?) {
                            isListening = false
                            val candidates = results
                                ?.getStringArrayList(
                                    SpeechRecognizer.RESULTS_RECOGNITION
                                )
                                .orEmpty()

                            // For contact commands, prefer the most complete recognised
                            // name candidate instead of accepting the first short fragment.
                            val callCandidates = candidates.filter {
                                resolveCommand(it)?.startsWith("call_contact:") == true
                            }
                            val spokenText = callCandidates.maxWithOrNull(
                                compareBy<String> {
                                    resolveCommand(it)
                                        ?.substringAfter(":")
                                        ?.split(" ")
                                        ?.size ?: 0
                                }.thenBy { it.length }
                            ) ?: candidates.firstOrNull {
                                resolveCommand(it) != null
                            } ?: candidates.firstOrNull()

                            if (!spokenText.isNullOrBlank()) {
                                handleCommand(spokenText)
                            } else {
                                updateNotification("No speech detected. Please try again.")
                                speak("Please repeat your command")
                                restartListening()
                            }
                        }

                        override fun onPartialResults(partialResults: Bundle?) {}
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    }
                )
            }

            val recognitionIntent =
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                    )
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE,
                        Locale.US.toLanguageTag()
                    )
                    putExtra(
                        RecognizerIntent.EXTRA_MAX_RESULTS,
                        3
                    )
                }

            if (!isListening) {
                isListening = true
                speechRecognizer?.startListening(recognitionIntent)
            }

        } catch (exception: Exception) {
            isListening = false
            updateNotification("Could not start listening")
            restartListening()
        }
    }

    private fun recognitionErrorMessage(error: Int): String {
        return when (error) {
            SpeechRecognizer.ERROR_AUDIO -> "Microphone audio error. Check microphone access."
            SpeechRecognizer.ERROR_NETWORK,
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network problem. Retrying voice recognition."
            SpeechRecognizer.ERROR_NO_MATCH,
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No clear speech detected. Listening again."
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Voice recognizer is busy. Retrying."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is missing."
            else -> "Voice recognition error ($error). Retrying."
        }
    }

    private fun restartListening() {
        handler.removeCallbacksAndMessages(null)

        if (!isStopping) {
            handler.postDelayed(
                { startSpeechRecognition() },
                RESTART_DELAY_MS
            )
        }
    }

    private fun normalizeCommand(text: String): String {
        return text.lowercase(Locale.ROOT)
            .trim()
            .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
            .replace(Regex("\\s+"), " ")
    }

    private fun editDistance(first: String, second: String): Int {
        if (first == second) return 0
        if (first.isEmpty()) return second.length
        if (second.isEmpty()) return first.length

        var previous = IntArray(second.length + 1) { it }
        for (i in first.indices) {
            val current = IntArray(second.length + 1)
            current[0] = i + 1
            for (j in second.indices) {
                val cost = if (first[i] == second[j]) 0 else 1
                current[j + 1] = minOf(
                    current[j] + 1,
                    previous[j + 1] + 1,
                    previous[j] + cost
                )
            }
            previous = current
        }
        return previous[second.length]
    }

    private fun fuzzyWordMatch(spoken: String, saved: String): Boolean {
        if (spoken == saved) return true
        if (spoken.length < 4 || saved.length < 4) return false
        val allowedErrors = when {
            minOf(spoken.length, saved.length) >= 8 -> 2
            minOf(spoken.length, saved.length) >= 4 -> 1
            else -> 0
        }
        return kotlin.math.abs(spoken.length - saved.length) <= allowedErrors &&
            editDistance(spoken, saved) <= allowedErrors
    }

    // Speech recognizers sometimes split or respell unfamiliar names.
    // Example: "Billi key" -> "Bilki". Build a conservative phonetic key
    // only for this fallback; ordinary matching remains exact/word-based.
    private fun phoneticContactKey(text: String): String {
        return normalizeCommand(text)
            .replace(" ", "")
            .replace(Regex("(.)\\1+"), "$1")
            .replace(Regex("key$"), "ki")
            .replace("ee", "i")
            .replace(Regex("y$"), "i")
    }

    private fun phoneticNameMatch(savedWord: String, requestedName: String): Boolean {
        val savedKey = phoneticContactKey(savedWord)
        val requestedKey = phoneticContactKey(requestedName)
        if (savedKey.length < 4 || requestedKey.length < 4) return false
        return kotlin.math.abs(savedKey.length - requestedKey.length) <= 1 &&
            editDistance(savedKey, requestedKey) <= 1
    }

    private fun contactNameMatches(savedName: String, requestedName: String): Boolean {
        val saved = normalizeCommand(savedName)
        val requested = normalizeCommand(requestedName)
        if (saved.isBlank() || requested.isBlank()) return false
        if (saved == requested) return true
        // Do not accept short fragments such as "Abdu" as a match for
        // a longer saved name. Require exact or word-level fuzzy matches.

        val savedWords = saved.split(" ").filter { it.isNotBlank() }
        val requestedWords = requested.split(" ").filter { it.isNotBlank() }
        if (requestedWords.size == 1) {
            return savedWords.any { fuzzyWordMatch(requestedWords.first(), it) }
        }

        // If ASR split one short contact name into multiple words, compare
        // the joined spoken phrase to each saved name word conservatively.
        if (savedWords.any { phoneticNameMatch(it, requested) }) return true

        val unmatchedSavedWords = savedWords.toMutableList()
        return requestedWords.all { requestedWord ->
            val matchIndex = unmatchedSavedWords.indexOfFirst {
                fuzzyWordMatch(requestedWord, it)
            }
            if (matchIndex >= 0) {
                unmatchedSavedWords.removeAt(matchIndex)
                true
            } else {
                false
            }
        }
    }

    private fun resolveCommand(spokenText: String): String? {
        var command = normalizeCommand(spokenText)

        command = command
            .replace(Regex("^(please |hey )+"), "")
            .replace(Regex("^(akhil )+"), "")
            .trim()

        if (command in setOf("stop listening", "stop assistant", "stop akhil")) {
            return "stop"
        }

        val callMatch = Regex("^(call|dial|phone) (.+)$").matchEntire(command)
        if (callMatch != null) {
            return "call_contact:${callMatch.groupValues[2]}"
        }

        command = command.replace(
            Regex("^(please )?(open|launch|start|show|go to|switch to) "),
            ""
        ).trim()

        return when (command) {
            "whatsapp", "whats app" -> "whatsapp"
            "facebook", "face book" -> "facebook"
            "chrome", "google chrome" -> "chrome"
            "chatgpt", "chat gpt" -> "chatgpt"
            "claude", "claude ai", "claud", "cloud", "clawed" -> "claude"
            "phone", "dialer", "make a call" -> "phone"
            "settings", "setting" -> "settings"
            "what time is it", "tell me the time", "current time", "time" -> "time"
            else -> null
        }
    }

    private fun handleCommand(spokenText: String) {
        updateNotification("You said: $spokenText")

        if (handlePendingContactSelection(spokenText)) return

        val resolvedCommand = resolveCommand(spokenText)
        if (resolvedCommand?.startsWith("call_contact:") == true) {
            callContact(resolvedCommand.substringAfter(":"))
            return
        }

        when (resolvedCommand) {
            "stop" -> {
                updateNotification("Stopping AKHIL Assistant")
                isStopping = true
                isListening = false
                speechRecognizer?.cancel()
                handler.postDelayed({ stopSelf() }, 300)
                return
            }

            "whatsapp" -> openApp("com.whatsapp", "WhatsApp")
            "facebook" -> openApp("com.facebook.katana", "Facebook")
            "chrome" -> openApp("com.android.chrome", "Chrome")
            "chatgpt" -> openApp("com.openai.chatgpt", "ChatGPT")
            "claude" -> openApp("com.anthropic.claude", "Claude")
            "phone" -> openSystemScreen(Intent(Intent.ACTION_DIAL), "Phone")
            "settings" -> openSystemScreen(
                Intent(android.provider.Settings.ACTION_SETTINGS),
                "Settings"
            )

            "time" -> {
                val currentTime = java.text.SimpleDateFormat(
                    "h:mm a",
                    Locale.getDefault()
                ).format(java.util.Date())
                updateNotification("The time is $currentTime")
                speak("The time is $currentTime")
                restartListening()
            }

            else -> {
                updateNotification("Command not recognized: $spokenText")
                speak("Sorry, I did not understand that command")
                restartListening()
            }
        }
    }


    private fun callContact(spokenName: String) {
        if (checkSelfPermission(android.Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            updateNotification("Contacts permission is needed")
            speak("Please allow contacts permission in AKHIL Assistant settings")
            restartListening()
            return
        }

        val requestedName = normalizeCommand(spokenName).removePrefix("my ").trim()
        val contacts = mutableListOf<ContactMatch>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )

        try {
            contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " COLLATE NOCASE ASC"
            )?.use { cursor ->
                val nameIndex = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
                )
                val numberIndex = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                )

                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIndex)?.trim().orEmpty()
                    val number = cursor.getString(numberIndex)?.trim().orEmpty()
                    if (name.isNotBlank() && number.isNotBlank()) {
                        contacts.add(ContactMatch(name, number))
                    }
                }
            }
        } catch (exception: Exception) {
            updateNotification("Could not read phone contacts")
            speak("I could not access your phone contacts")
            restartListening()
            return
        }

        // Collapse duplicate rows exposed by linked Google/SIM/device accounts,
        // while keeping genuinely different numbers for the same contact.
        val uniqueContacts = contacts.distinctBy {
            normalizeCommand(it.name) to it.number.filter { digit -> digit.isDigit() }
        }

        val exactMatches = uniqueContacts.filter {
            normalizeCommand(it.name) == requestedName
        }
        val matches = if (exactMatches.isNotEmpty()) {
            exactMatches
        } else {
            uniqueContacts.filter {
                contactNameMatches(it.name, requestedName)
            }
        }

        if (matches.isEmpty()) {
            updateNotification("Contact not found: $spokenName")
            speak("I could not find $spokenName in your contacts")
            restartListening()
            return
        }

        val distinctNames = matches.distinctBy { normalizeCommand(it.name) }
        if (distinctNames.size > 1) {
            pendingContactMatches = matches
            val names = distinctNames.take(5).joinToString(", ") { it.name }
            updateNotification("More than one contact matched. Please say the full name.")
            speak("I found more than one matching contact. Please say the full name: $names")
            restartListening()
            return
        }

        if (matches.size > 1) {
            pendingContactMatches = matches
            val choices = matches.take(5).indices.joinToString(", ") { index ->
                when (index) {
                    0 -> "first number"
                    1 -> "second number"
                    2 -> "third number"
                    3 -> "fourth number"
                    else -> "fifth number"
                }
            }
            updateNotification("Multiple numbers found for ${matches.first().name}")
            speak("I found multiple numbers for ${matches.first().name}. Say $choices")
            restartListening()
            return
        }

        openContactDialler(matches.first())
    }

    private fun handlePendingContactSelection(spokenText: String): Boolean {
        val pending = pendingContactMatches ?: return false
        val answer = normalizeCommand(spokenText)
            .replace(Regex("^(please |hey |akhil )+"), "")
            .trim()

        val selectedIndex = when (answer) {
            "first", "first number", "number one", "one", "1" -> 0
            "second", "second number", "number two", "two", "2" -> 1
            "third", "third number", "number three", "three", "3" -> 2
            "fourth", "fourth number", "number four", "four", "4" -> 3
            "fifth", "fifth number", "number five", "five", "5" -> 4
            else -> -1
        }

        if (selectedIndex >= 0) {
            if (selectedIndex < pending.size) {
                pendingContactMatches = null
                openContactDialler(pending[selectedIndex])
            } else {
                speak("That number option is not available. Please try again.")
                restartListening()
            }
            return true
        }

        val exact = pending.filter { normalizeCommand(it.name) == answer }
        val matches = if (exact.isNotEmpty()) exact else pending.filter {
            contactNameMatches(it.name, answer)
        }

        if (matches.isEmpty()) {
            speak("I could not identify that contact. Please say the full contact name or choose a number.")
            restartListening()
            return true
        }

        val distinctNames = matches.distinctBy { normalizeCommand(it.name) }
        if (distinctNames.size > 1) {
            pendingContactMatches = matches
            speak("I still found more than one contact. Please say the full name.")
            restartListening()
            return true
        }

        if (matches.size > 1) {
            pendingContactMatches = matches
            speak("There are multiple numbers for ${matches.first().name}. Say first number, second number, or another listed option.")
            restartListening()
            return true
        }

        pendingContactMatches = null
        openContactDialler(matches.first())
        return true
    }

    private fun openContactDialler(contact: ContactMatch) {
        val dialIntent = Intent(
            Intent.ACTION_DIAL,
            Uri.fromParts("tel", contact.number, null)
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        updateNotification("Preparing dialler for ${contact.name}")
        speak("I found ${contact.name}. The phone number is ${contact.number}. Please review it before calling.")

        handler.postDelayed({
            if (isStopping) return@postDelayed
            try {
                startActivity(dialIntent)
                updateNotification("Dialler ready for ${contact.name}")
            } catch (exception: Exception) {
                updateNotification("Could not open the phone dialler")
                speak("I could not open the phone dialler")
                restartListening()
            }
        }, 2800L)
    }

    private fun openApp(packageName: String, appName: String) {
        val launchIntent =
            packageManager.getLaunchIntentForPackage(packageName)

        if (launchIntent == null) {
            updateNotification("$appName is not installed")
            speak("$appName is not installed")
            restartListening()
            return
        }

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        try {
            startActivity(launchIntent)
            updateNotification("Opening $appName")
            speak("Opening $appName")
            restartListening()
        } catch (exception: Exception) {
            updateNotification("Could not open $appName")
            speak("Could not open $appName")
            restartListening()
        }
    }

    private fun openSystemScreen(
        intent: Intent,
        screenName: String
    ) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        try {
            startActivity(intent)
            updateNotification("Opening $screenName")
            speak("Opening $screenName")
            restartListening()
        } catch (exception: Exception) {
            updateNotification("Could not open $screenName")
            speak("Could not open $screenName")
            restartListening()
        }
    }

    override fun onDestroy() {
        isStopping = true

        handler.removeCallbacksAndMessages(null)

        speechRecognizer?.cancel()
        speechRecognizer?.destroy()
        speechRecognizer = null

        textToSpeech?.stop()
        textToSpeech?.shutdown()
        textToSpeech = null

        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
