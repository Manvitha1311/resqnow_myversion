package com.resqnow.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.telephony.SmsManager
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import java.util.*

/**
 * This is the "voice module": a foreground service that keeps the mic open,
 * listens for emergency keywords, and texts your emergency contacts (with a
 * live location link) the moment one is heard.
 *
 * It's started/stopped from DashboardScreen's "START MONITORING" button in
 * MainActivity.kt, and reads its settings from the same "ResQNowPrefs"
 * SharedPreferences that DetailsScreen/DashboardScreen write to.
 */
class EmergencyDetectionService : Service() {

    private var speechRecognizer: SpeechRecognizer? = null
    private val channelId = "EmergencyDetectionChannel"
    private val notificationId = 1
    private val handler = Handler(Looper.getMainLooper())
    private var isListening = false

    // Every minute, re-check whether we should currently be listening
    // (based on the Active Monitoring Hours set on the Dashboard).
    private val checkTimeRunnable = object : Runnable {
        override fun run() {
            checkTimeAndToggleListening()
            handler.postDelayed(this, 60000)
        }
    }

    // Fires a last-known-location alert if the phone is being shut down while
    // monitoring was active - useful if someone forces a shutdown to try to
    // silence the app.
    private val shutdownReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SHUTDOWN) {
                Log.d("ResQNow", "Device shutting down - triggering last location alert")
                triggerEmergencyResponse(isShutdown = true)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(notificationId, createNotification("Service started"))

        // Defensive check: if RECORD_AUDIO was revoked after the Dashboard's
        // permission check (e.g. user revoked it from Settings while the
        // service was already running), stop cleanly instead of crashing.
        if (!hasPermission(Manifest.permission.RECORD_AUDIO)) {
            Log.e("ResQNow", "RECORD_AUDIO permission missing, stopping service")
            updateNotification("Microphone permission missing - monitoring stopped")
            stopSelf()
            return
        }

        initializeSpeechRecognizer()
        handler.post(checkTimeRunnable)

        val filter = IntentFilter(Intent.ACTION_SHUTDOWN)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Android 13+ requires RECEIVER_EXPORTED or RECEIVER_NOT_EXPORTED
            // to be specified explicitly, or this throws a SecurityException.
            // This is a system broadcast we're listening to (not sending), so
            // it doesn't need to be exported to other apps.
            registerReceiver(shutdownReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(shutdownReceiver, filter)
        }
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                channelId,
                "Emergency Detection Service",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(serviceChannel)
        }
    }

    private fun createNotification(content: String): Notification {
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("ResQNow Monitoring")
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(content: String) {
        val notification = createNotification(content)
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(notificationId, notification)
    }

    private fun checkTimeAndToggleListening() {
        val sharedPrefs = getSharedPreferences("ResQNowPrefs", MODE_PRIVATE)
        val startTimeStr = sharedPrefs.getString("start_time", "09:00") ?: "09:00"
        val endTimeStr = sharedPrefs.getString("end_time", "20:00") ?: "20:00"

        if (isCurrentTimeWithinRange(startTimeStr, endTimeStr)) {
            if (!isListening) {
                Log.d("ResQNow", "Starting listening (within time range)")
                isListening = true
                updateNotification("Listening for emergency keywords...")
                startListening()
            }
        } else {
            if (isListening) {
                Log.d("ResQNow", "Stopping listening (outside time range)")
                isListening = false
                updateNotification("Monitoring paused (outside active hours)")
                speechRecognizer?.stopListening()
            }
        }
    }

    private fun isCurrentTimeWithinRange(start: String, end: String): Boolean {
        val now = Calendar.getInstance()
        val currentMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)

        val startParts = start.split(":")
        val startMinutes = (startParts.getOrNull(0)?.toIntOrNull() ?: 9) * 60 + (startParts.getOrNull(1)?.toIntOrNull() ?: 0)

        val endParts = end.split(":")
        val endMinutes = (endParts.getOrNull(0)?.toIntOrNull() ?: 20) * 60 + (endParts.getOrNull(1)?.toIntOrNull() ?: 0)

        return if (startMinutes <= endMinutes) {
            currentMinutes in startMinutes..endMinutes
        } else {
            // Range crosses midnight, e.g. 22:00 -> 06:00
            currentMinutes >= startMinutes || currentMinutes <= endMinutes
        }
    }

    private fun initializeSpeechRecognizer() {
        if (SpeechRecognizer.isRecognitionAvailable(this)) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    Log.d("ResQNow", "Ready for speech")
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}

                override fun onError(error: Int) {
                    Log.e("ResQNow", "Speech recognition error: $error")
                    if (isListening) {
                        when (error) {
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> speechRecognizer?.cancel()
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> Log.d("ResQNow", "Timeout, restarting...")
                            SpeechRecognizer.ERROR_NO_MATCH -> Log.d("ResQNow", "No match, restarting...")
                        }
                        // Retry after a short delay to avoid rapid-fire looping
                        // when there's a persistent error.
                        handler.postDelayed({ if (isListening) startListening() }, 1000)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    matches?.let {
                        for (match in it) {
                            Log.d("ResQNow", "Heard: $match")
                            if (isEmergencyKeyword(match)) {
                                triggerEmergencyResponse()
                                break
                            }
                        }
                    }
                    // Recognition sessions end after each phrase - restart to
                    // keep listening continuously.
                    if (isListening) startListening()
                }

                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        } else {
            Log.e("ResQNow", "Speech recognition not available on this device")
            updateNotification("Speech recognition unavailable on this device")
        }
    }

    private fun startListening() {
        if (speechRecognizer == null) return
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // Prefer the on-device/offline recognizer where the OEM supports
            // one - important since this app targets areas with poor/no
            // mobile data. Ignored harmlessly on devices with no offline model.
            intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            speechRecognizer?.startListening(intent)
        } catch (e: Exception) {
            Log.e("ResQNow", "Error starting listening", e)
        }
    }

    // ---- THIS is the actual "keyword detection" list ----
    // Add/remove words here to tune what triggers an alert. Matching is
    // case-insensitive and works on partial matches within the sentence
    // (e.g. "please help me" matches "help").
    private fun isEmergencyKeyword(text: String): Boolean {
        val keywords = listOf(
            "help", "bachao", "bachav", "kaapadi", "emergency", "save me"
        )
        return keywords.any { text.contains(it, ignoreCase = true) }
    }

    @SuppressLint("MissingPermission")
    private fun triggerEmergencyResponse(isShutdown: Boolean = false) {
        Log.d("ResQNow", "Emergency Response Triggered (Shutdown=$isShutdown)")

        if (!hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) &&
            !hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
        ) {
            val prefix = if (isShutdown) "[Shutdown Alert] " else ""
            sendEmergencySMS(prefix + "Location permission not granted")
            return
        }

        val fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
            .addOnSuccessListener { location ->
                val prefix = if (isShutdown) "[Shutdown Alert] " else ""
                if (location != null) {
                    val locationUrl = "https://www.google.com/maps/search/?api=1&query=${location.latitude},${location.longitude}"
                    sendEmergencySMS(prefix + locationUrl)
                } else {
                    sendEmergencySMS(prefix + "Location not available")
                }
            }
            .addOnFailureListener {
                val prefix = if (isShutdown) "[Shutdown Alert] " else ""
                sendEmergencySMS(prefix + "Location could not be fetched")
            }
    }

    private fun sendEmergencySMS(locationInfo: String) {
        val sharedPrefs = getSharedPreferences("ResQNowPrefs", MODE_PRIVATE)
        val isTestMode = sharedPrefs.getBoolean("test_mode", false)
        val savedContacts = sharedPrefs.getStringSet("emergency_contacts", emptySet()) ?: emptySet()
        val parentNumber = sharedPrefs.getString("parent_number", "") ?: ""
        val policeNumber = sharedPrefs.getString("police_number", "") ?: ""

        val allContacts = (savedContacts + parentNumber + policeNumber)
            .filter { it.isNotBlank() }
            .toSet()

        val message = "EMERGENCY! I need help. My current location: $locationInfo"

        if (isTestMode) {
            Log.d("ResQNow", "[TEST MODE] Would send SMS: $message")
            handler.post {
                Toast.makeText(this, "[TEST MODE] SOS Triggered!", Toast.LENGTH_LONG).show()
            }
            return
        }

        if (allContacts.isEmpty()) {
            Log.e("ResQNow", "No contacts configured, cannot send SMS")
            return
        }

        if (!hasPermission(Manifest.permission.SEND_SMS)) {
            Log.e("ResQNow", "SEND_SMS permission missing, cannot send emergency SMS")
            return
        }

        val smsManager: SmsManager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        }

        for (contact in allContacts) {
            try {
                // Splitting avoids silent truncation - the message plus a
                // full maps URL is usually longer than one 160-char SMS.
                val parts = smsManager.divideMessage(message)
                smsManager.sendMultipartTextMessage(contact, null, parts, null, null)
                Log.d("ResQNow", "SMS sent to $contact")
            } catch (e: Exception) {
                Log.e("ResQNow", "Failed to send SMS to $contact", e)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        checkTimeAndToggleListening()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        isListening = false
        handler.removeCallbacks(checkTimeRunnable)
        speechRecognizer?.destroy()
        try {
            unregisterReceiver(shutdownReceiver)
        } catch (_: Exception) {
            // Ignore if it was never registered (e.g. onCreate returned early)
        }
    }
}