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
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.*
import java.util.*

class EmergencyDetectionService : Service() {

    // ============================================================
    // VOICE RECOGNITION
    // ============================================================

    private var speechRecognizer: SpeechRecognizer? = null

    // ============================================================
    // GPS
    // ============================================================

    private lateinit var fusedLocationClient: FusedLocationProviderClient

    private var latestLatitude: Double? = null
    private var latestLongitude: Double? = null

    /*
     * Location is updated every 30 seconds.
     *
     * fastestInterval = 15 seconds means Android can provide
     * an update sooner if another location source provides one.
     */
    private val locationRequest = LocationRequest.Builder(
        Priority.PRIORITY_HIGH_ACCURACY,
        30_000L
    )
        .setMinUpdateIntervalMillis(15_000L)
        .setWaitForAccurateLocation(false)
        .build()

    private val locationCallback = object : LocationCallback() {

        override fun onLocationResult(locationResult: LocationResult) {

            val location = locationResult.lastLocation

            if (location != null) {

                latestLatitude = location.latitude
                latestLongitude = location.longitude

                Log.d(
                    "ResQNowGPS",
                    "Location updated: $latestLatitude, $latestLongitude"
                )

                updateNotification(
                    "Monitoring active • Location updated"
                )
            }
        }
    }

    // ============================================================
    // NOTIFICATION
    // ============================================================

    private val channelId = "EmergencyDetectionChannel"
    private val notificationId = 1

    // ============================================================
    // HANDLER
    // ============================================================

    private val handler = Handler(Looper.getMainLooper())

    private var isListening = false

    // ============================================================
    // CHECK ACTIVE HOURS
    // ============================================================

    private val checkTimeRunnable = object : Runnable {

        override fun run() {

            checkTimeAndToggleListening()

            handler.postDelayed(
                this,
                60_000
            )
        }
    }

    // ============================================================
    // SHUTDOWN RECEIVER
    // ============================================================

    private val shutdownReceiver = object : BroadcastReceiver() {

        override fun onReceive(
            context: Context?,
            intent: Intent?
        ) {

            if (intent?.action == Intent.ACTION_SHUTDOWN) {

                Log.d(
                    "ResQNow",
                    "Device shutting down - triggering last location alert"
                )

                triggerEmergencyResponse(
                    isShutdown = true
                )
            }
        }
    }

    // ============================================================
    // SERVICE CREATED
    // ============================================================

    override fun onCreate() {

        super.onCreate()

        // Create GPS client
        fusedLocationClient =
            LocationServices.getFusedLocationProviderClient(this)

        // Notification
        createNotificationChannel()

        startForeground(
            notificationId,
            createNotification("Starting ResQNow monitoring...")
        )

        // Voice recognition
        initializeSpeechRecognizer()

        // Start checking active hours
        handler.post(checkTimeRunnable)

        // Register shutdown receiver
        val filter = IntentFilter(Intent.ACTION_SHUTDOWN)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {

            registerReceiver(
                shutdownReceiver,
                filter,
                Context.RECEIVER_NOT_EXPORTED
            )

        } else {

            @Suppress("DEPRECATION")
            registerReceiver(
                shutdownReceiver,
                filter
            )
        }

        // Start continuous GPS
        startLocationTracking()

        Log.d(
            "ResQNow",
            "EmergencyDetectionService created"
        )
    }

    // ============================================================
    // NOTIFICATION CHANNEL
    // ============================================================

    private fun createNotificationChannel() {

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

            val serviceChannel = NotificationChannel(
                channelId,
                "Emergency Detection Service",
                NotificationManager.IMPORTANCE_LOW
            )

            val manager =
                getSystemService(NotificationManager::class.java)

            manager?.createNotificationChannel(
                serviceChannel
            )
        }
    }

    // ============================================================
    // CREATE NOTIFICATION
    // ============================================================

    private fun createNotification(
        content: String
    ): Notification {

        return NotificationCompat.Builder(
            this,
            channelId
        )
            .setContentTitle("ResQNow Monitoring")
            .setContentText(content)
            .setSmallIcon(
                android.R.drawable.ic_btn_speak_now
            )
            .setPriority(
                NotificationCompat.PRIORITY_LOW
            )
            .setOngoing(true)
            .build()
    }

    // ============================================================
    // UPDATE NOTIFICATION
    // ============================================================

    private fun updateNotification(
        content: String
    ) {

        val notification =
            createNotification(content)

        val manager =
            getSystemService(NotificationManager::class.java)

        manager?.notify(
            notificationId,
            notification
        )
    }

    // ============================================================
    // START CONTINUOUS LOCATION TRACKING
    // ============================================================

    @SuppressLint("MissingPermission")
    private fun startLocationTracking() {

        if (
            ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED &&
            ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) {

            Log.e(
                "ResQNowGPS",
                "Location permission not granted"
            )

            return
        }

        Log.d(
            "ResQNowGPS",
            "Starting continuous location tracking"
        )

        fusedLocationClient.requestLocationUpdates(
            locationRequest,
            locationCallback,
            Looper.getMainLooper()
        )

        updateNotification(
            "Monitoring active • GPS tracking ON"
        )
    }

    // ============================================================
    // STOP CONTINUOUS LOCATION TRACKING
    // ============================================================

    private fun stopLocationTracking() {

        fusedLocationClient.removeLocationUpdates(
            locationCallback
        )

        Log.d(
            "ResQNowGPS",
            "Continuous location tracking stopped"
        )
    }

    // ============================================================
    // CHECK ACTIVE HOURS
    // ============================================================

    private fun checkTimeAndToggleListening() {

        val sharedPrefs =
            getSharedPreferences(
                "ResQNowPrefs",
                MODE_PRIVATE
            )

        val startTimeStr =
            sharedPrefs.getString(
                "start_time",
                "09:00"
            ) ?: "09:00"

        val endTimeStr =
            sharedPrefs.getString(
                "end_time",
                "20:00"
            ) ?: "20:00"

        if (
            isCurrentTimeWithinRange(
                startTimeStr,
                endTimeStr
            )
        ) {

            if (!isListening) {

                Log.d(
                    "ResQNow",
                    "Starting listening"
                )

                isListening = true

                updateNotification(
                    "Listening for emergency keywords..."
                )

                startListening()
            }

        } else {

            if (isListening) {

                Log.d(
                    "ResQNow",
                    "Stopping listening outside active hours"
                )

                isListening = false

                updateNotification(
                    "Monitoring paused outside active hours"
                )

                speechRecognizer?.stopListening()
            }
        }
    }

    // ============================================================
    // CHECK TIME RANGE
    // ============================================================

    private fun isCurrentTimeWithinRange(
        start: String,
        end: String
    ): Boolean {

        val now = Calendar.getInstance()

        val currentMinutes =
            now.get(Calendar.HOUR_OF_DAY) * 60 +
                    now.get(Calendar.MINUTE)

        val startParts =
            start.split(":")

        val startMinutes =
            startParts[0].toInt() * 60 +
                    startParts[1].toInt()

        val endParts =
            end.split(":")

        val endMinutes =
            endParts[0].toInt() * 60 +
                    endParts[1].toInt()

        return if (startMinutes <= endMinutes) {

            currentMinutes in startMinutes..endMinutes

        } else {

            // Time range crosses midnight
            currentMinutes >= startMinutes ||
                    currentMinutes <= endMinutes
        }
    }

    // ============================================================
    // SPEECH RECOGNIZER
    // ============================================================

    private fun initializeSpeechRecognizer() {

        if (
            SpeechRecognizer.isRecognitionAvailable(
                this
            )
        ) {

            speechRecognizer =
                SpeechRecognizer.createSpeechRecognizer(
                    this
                )

            speechRecognizer?.setRecognitionListener(
                object : RecognitionListener {

                    override fun onReadyForSpeech(
                        params: Bundle?
                    ) {

                        Log.d(
                            "ResQNow",
                            "Ready for speech"
                        )
                    }

                    override fun onBeginningOfSpeech() {}

                    override fun onRmsChanged(
                        rmsdB: Float
                    ) {}

                    override fun onBufferReceived(
                        buffer: ByteArray?
                    ) {}

                    override fun onEndOfSpeech() {}

                    override fun onError(
                        error: Int
                    ) {

                        Log.e(
                            "ResQNow",
                            "Speech recognition error: $error"
                        )

                        if (isListening) {

                            when (error) {

                                SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                                    speechRecognizer?.cancel()

                                SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                                    Log.d(
                                        "ResQNow",
                                        "Speech timeout"
                                    )

                                SpeechRecognizer.ERROR_NO_MATCH ->
                                    Log.d(
                                        "ResQNow",
                                        "No match"
                                    )
                            }

                            handler.postDelayed({

                                if (isListening) {
                                    startListening()
                                }

                            }, 1000)
                        }
                    }

                    override fun onResults(
                        results: Bundle?
                    ) {

                        val matches =
                            results?.getStringArrayList(
                                SpeechRecognizer.RESULTS_RECOGNITION
                            )

                        matches?.let {

                            for (match in it) {

                                Log.d(
                                    "ResQNow",
                                    "Heard: $match"
                                )

                                if (
                                    isEmergencyKeyword(
                                        match
                                    )
                                ) {

                                    triggerEmergencyResponse()

                                    break
                                }
                            }
                        }

                        if (isListening) {
                            startListening()
                        }
                    }

                    override fun onPartialResults(
                        partialResults: Bundle?
                    ) {}

                    override fun onEvent(
                        eventType: Int,
                        params: Bundle?
                    ) {}
                }
            )
        }
    }

    // ============================================================
    // START LISTENING
    // ============================================================

    private fun startListening() {

        try {

            val intent =
                Intent(
                    RecognizerIntent.ACTION_RECOGNIZE_SPEECH
                )

            intent.putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )

            intent.putExtra(
                RecognizerIntent.EXTRA_LANGUAGE,
                Locale.getDefault()
            )

            intent.putExtra(
                RecognizerIntent.EXTRA_PARTIAL_RESULTS,
                true
            )

            speechRecognizer?.startListening(
                intent
            )

        } catch (e: Exception) {

            Log.e(
                "ResQNow",
                "Error starting speech recognition",
                e
            )
        }
    }

    // ============================================================
    // EMERGENCY KEYWORDS
    // ============================================================

    private fun isEmergencyKeyword(
        text: String
    ): Boolean {

        val keywords = listOf(
            "help",
            "bachao",
            "kaapadi",
            "emergency",
            "save me"
        )

        return keywords.any {
            text.contains(
                it,
                ignoreCase = true
            )
        }
    }

    // ============================================================
    // EMERGENCY RESPONSE
    // ============================================================

    @SuppressLint("MissingPermission")
    private fun triggerEmergencyResponse(
        isShutdown: Boolean = false
    ) {

        Log.d(
            "ResQNow",
            "Emergency Response Triggered"
        )

        updateNotification(
            "🚨 Emergency detected! Getting location..."
        )

        /*
         * We already have the latest continuously tracked
         * location. But during an SOS we request a fresh,
         * high-accuracy location as well.
         */

        if (
            latestLatitude != null &&
            latestLongitude != null
        ) {

            Log.d(
                "ResQNowGPS",
                "Using latest tracked location: " +
                        "$latestLatitude, $latestLongitude"
            )
        }

        fusedLocationClient.getCurrentLocation(
            Priority.PRIORITY_HIGH_ACCURACY,
            null
        )
            .addOnSuccessListener { location ->

                val latitude: Double?
                val longitude: Double?

                if (location != null) {

                    // Update latest location
                    latestLatitude =
                        location.latitude

                    latestLongitude =
                        location.longitude

                    latitude =
                        location.latitude

                    longitude =
                        location.longitude

                    Log.d(
                        "ResQNowGPS",
                        "Fresh SOS location: " +
                                "$latitude, $longitude"
                    )

                } else {

                    // Fall back to latest tracked location
                    latitude = latestLatitude
                    longitude = latestLongitude

                    Log.d(
                        "ResQNowGPS",
                        "Fresh location unavailable. " +
                                "Using latest tracked location."
                    )
                }

                val locationUrl =
                    if (
                        latitude != null &&
                        longitude != null
                    ) {

                        "https://www.google.com/maps/search/?api=1&query=$latitude,$longitude"

                    } else {

                        "Location not available"
                    }

                val prefix =
                    if (isShutdown) {
                        "[Shutdown Alert] "
                    } else {
                        ""
                    }

                sendEmergencySMS(
                    prefix + locationUrl
                )
            }
            .addOnFailureListener { exception ->

                Log.e(
                    "ResQNowGPS",
                    "Failed to get SOS location",
                    exception
                )

                /*
                 * If fresh GPS fails, still send the last
                 * continuously tracked location.
                 */

                val locationUrl =
                    if (
                        latestLatitude != null &&
                        latestLongitude != null
                    ) {

                        "https://www.google.com/maps/search/?api=1&query=" +
                                "$latestLatitude,$latestLongitude"

                    } else {

                        "Location could not be fetched"
                    }

                val prefix =
                    if (isShutdown) {
                        "[Shutdown Alert] "
                    } else {
                        ""
                    }

                sendEmergencySMS(
                    prefix + locationUrl
                )
            }
    }

    // ============================================================
    // SEND EMERGENCY SMS
    // ============================================================

    private fun sendEmergencySMS(
        locationInfo: String
    ) {

        val sharedPrefs =
            getSharedPreferences(
                "ResQNowPrefs",
                MODE_PRIVATE
            )

        val isTestMode =
            sharedPrefs.getBoolean(
                "test_mode",
                false
            )

        val savedContacts =
            sharedPrefs.getStringSet(
                "emergency_contacts",
                emptySet()
            ) ?: emptySet()

        val parentNumber =
            sharedPrefs.getString(
                "parent_number",
                ""
            ) ?: ""

        val allContacts =
            if (parentNumber.isNotBlank()) {

                savedContacts + parentNumber

            } else {

                savedContacts
            }

        val message =
            "🚨 EMERGENCY! I need help.\n" +
                    "My current location:\n" +
                    locationInfo

        // ========================================================
        // TEST MODE
        // ========================================================

        if (isTestMode) {

            Log.d(
                "ResQNow",
                "[TEST MODE] Would send SMS: $message"
            )

            handler.post {

                Toast.makeText(
                    this,
                    "[TEST MODE] SOS Triggered!",
                    Toast.LENGTH_LONG
                ).show()
            }

            return
        }

        // ========================================================
        // SMS MANAGER
        // ========================================================

        val smsManager: SmsManager =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {

                getSystemService(
                    SmsManager::class.java
                )

            } else {

                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }

        // ========================================================
        // SEND TO ALL CONTACTS
        // ========================================================

        for (contact in allContacts) {

            try {

                smsManager.sendTextMessage(
                    contact,
                    null,
                    message,
                    null,
                    null
                )

                Log.d(
                    "ResQNow",
                    "SMS sent to $contact"
                )

            } catch (e: Exception) {

                Log.e(
                    "ResQNow",
                    "Failed to send SMS to $contact",
                    e
                )
            }
        }
    }

    // ============================================================
    // SERVICE START
    // ============================================================

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {

        checkTimeAndToggleListening()

        /*
         * Make sure GPS tracking is active if the service
         * gets restarted by Android.
         */

        startLocationTracking()

        return START_STICKY
    }

    // ============================================================
    // SERVICE BIND
    // ============================================================

    override fun onBind(
        intent: Intent?
    ): IBinder? = null

    // ============================================================
    // SERVICE DESTROYED
    // ============================================================

    override fun onDestroy() {

        Log.d(
            "ResQNow",
            "EmergencyDetectionService destroyed"
        )

        isListening = false

        handler.removeCallbacks(
            checkTimeRunnable
        )

        speechRecognizer?.stopListening()
        speechRecognizer?.destroy()

        // IMPORTANT:
        // Stop continuous GPS tracking
        stopLocationTracking()

        try {

            unregisterReceiver(
                shutdownReceiver
            )

        } catch (_: Exception) {

            // Ignore if receiver was not registered
        }

        super.onDestroy()
    }
}