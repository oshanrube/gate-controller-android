package com.oshanrube.gatecontroller

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Which kind of board is being set up. The two sit on different access points, and a beacon
 * also needs a name, so the flow is told up front rather than discovering it once connected.
 */
enum class DeviceKind(val apSsid: String, val label: String, val needsName: Boolean) {
    GATE("GateControllerAP", "gate controller", false),
    BEACON("GateControllerBeaconAP", "beacon", true);

    companion object {
        fun from(raw: String?): DeviceKind = if (raw == "beacon") BEACON else GATE
    }
}

/** What the screen is showing. One flow, driven entirely by the view model. */
sealed interface ProvisionUiState {
    /** Trading the ticket for the board's credential, before anything is shown to fill in. */
    data object Preparing : ProvisionUiState

    /** Asking for the Wi-Fi the board should join (and a name, for a beacon). */
    data class Form(
        val kind: DeviceKind,
        val ssid: String = "",
        val password: String = "",
        val beaconName: String = "",
        val error: String? = null,
    ) : ProvisionUiState

    /** Joining the board's access point and handing it its settings. */
    data class Working(val message: String) : ProvisionUiState

    /** Settings delivered. The board is restarting; whether it reaches the Wi-Fi is its own story. */
    data object Done : ProvisionUiState

    /** A dead end the user cannot fix by editing the form (bad link, too old an Android). */
    data class Failed(val message: String) : ProvisionUiState
}

/**
 * Drives the native "add a gate or beacon" flow.
 *
 * The ticket arrives from the web app over a custom scheme. The flow:
 *   1. trade the ticket for an owner-scoped device token (on the phone's normal network);
 *   2. ask for the Wi-Fi the board should join;
 *   3. join the board's own access point and POST those settings, plus the device token, to
 *      the firmware's captive-portal save endpoint.
 *
 * The board stores the device token and presents it to the API from then on, so the account's
 * password never travels and nothing reusable is left on the phone.
 */
class ProvisionViewModel(application: Application) : AndroidViewModel(application) {

    private val _state = MutableStateFlow<ProvisionUiState>(ProvisionUiState.Preparing)
    val state: StateFlow<ProvisionUiState> = _state.asStateFlow()

    private val host: String = application.getString(R.string.host_name)

    private var started = false
    private var kind: DeviceKind = DeviceKind.GATE
    private var ticket: String = ""
    private var deviceToken: String = ""

    /** Called once with the deep link's values; repeat calls (e.g. a relaunch) are ignored. */
    fun start(rawTicket: String?, rawKind: String?) {
        if (started) return
        started = true
        kind = DeviceKind.from(rawKind)
        ticket = rawTicket.orEmpty()

        if (ticket.isBlank()) {
            _state.value = ProvisionUiState.Failed(
                "This setup link is incomplete. Go back to the app and tap Add again.",
            )
            return
        }

        viewModelScope.launch { exchangeTicket() }
    }

    fun onSsidChange(value: String) = updateForm { it.copy(ssid = value, error = null) }
    fun onPasswordChange(value: String) = updateForm { it.copy(password = value, error = null) }
    fun onBeaconNameChange(value: String) = updateForm { it.copy(beaconName = value, error = null) }

    private inline fun updateForm(transform: (ProvisionUiState.Form) -> ProvisionUiState.Form) {
        val current = _state.value
        if (current is ProvisionUiState.Form) _state.value = transform(current)
    }

    /** Validates the form and runs the join-and-send. */
    fun submit() {
        val form = _state.value as? ProvisionUiState.Form ?: return

        if (form.ssid.isBlank()) {
            _state.value = form.copy(error = "Enter the Wi-Fi network name.")
            return
        }
        if (kind.needsName && form.beaconName.isBlank()) {
            _state.value = form.copy(error = "Give this beacon a name.")
            return
        }

        viewModelScope.launch { joinAndSend(form) }
    }

    private suspend fun exchangeTicket() {
        try {
            val token = withContext(Dispatchers.IO) { requestDeviceToken() }
            deviceToken = token

            // The automatic join is Android 10+; older phones have no system join dialog to
            // lean on, so send them to the board's own Wi-Fi page rather than down a path that
            // cannot finish here.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                _state.value = ProvisionUiState.Failed(
                    "Setting a device up from the app needs Android 10 or newer. On this phone, "
                        + "connect to the ${kind.apSsid} Wi-Fi network and set it up from the page "
                        + "that opens.",
                )
                return
            }

            _state.value = ProvisionUiState.Form(kind = kind)
        } catch (expired: TicketRejected) {
            _state.value = ProvisionUiState.Failed(expired.message!!)
        } catch (io: IOException) {
            _state.value = ProvisionUiState.Failed(
                "Couldn't reach the server to check your setup link. Check your connection and "
                    + "try again from the app.",
            )
        }
    }

    private suspend fun joinAndSend(form: ProvisionUiState.Form) {
        // Guarded for the lint flow analysis as much as for safety: the form is only ever shown
        // on Android 10+ (exchangeTicket turns older phones away), but the automatic join below
        // calls Q-level APIs, so the guard has to be where the call is.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            _state.value = form.copy(error = "Setting a device up from the app needs Android 10 or newer.")
            return
        }

        _state.value = ProvisionUiState.Working("Connecting to the ${kind.label}…")

        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
        var callback: ConnectivityManager.NetworkCallback? = null
        try {
            val network = withTimeout(JOIN_TIMEOUT_MS) {
                requestBoardNetwork(cm, kind.apSsid) { callback = it }
            }

            _state.value = ProvisionUiState.Working("Sending settings to the ${kind.label}…")
            withContext(Dispatchers.IO) { postWifiSave(network, form) }

            _state.value = ProvisionUiState.Done
        } catch (timeout: TimeoutCancellationException) {
            _state.value = form.copy(
                error = "Couldn't connect to the ${kind.label}. Make sure it is powered on and in "
                    + "setup mode, then try again.",
            )
        } catch (io: IOException) {
            _state.value = form.copy(
                error = "Couldn't send the settings to the ${kind.label}. Make sure you stayed on "
                    + "its Wi-Fi network, then try again.",
            )
        } finally {
            // Let go of the board's access point so the phone returns to its normal network.
            callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        }
    }

    /** POST the ticket to the public exchange endpoint and read back the device token. */
    @Throws(IOException::class, TicketRejected::class)
    private fun requestDeviceToken(): String {
        val url = URL("https://$host/device-provisioning/exchange")
        val body = JSONObject()
            .put("ticket", ticket)
            .put("name", if (kind == DeviceKind.BEACON) "Beacon (added from phone)" else "Gate (added from phone)")
            .toString()

        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = HTTP_CONNECT_TIMEOUT_MS
            readTimeout = HTTP_READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                val error = conn.errorStream?.readBytes()?.toString(Charsets.UTF_8).orEmpty()
                throw TicketRejected(messageForExchangeError(error))
            }

            val token = JSONObject(conn.inputStream.readBytes().toString(Charsets.UTF_8))
                .optString("device_token")
            if (token.isBlank()) throw IOException("No device token in the response.")
            return token
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Ask the system to join the board's open access point, which puts a "connect to this
     * network?" dialog in front of the user. Resolves with the network once it is up.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun requestBoardNetwork(
        cm: ConnectivityManager,
        ssid: String,
        keepCallback: (ConnectivityManager.NetworkCallback) -> Unit,
    ): Network = suspendCancellableCoroutine { cont ->
        val specifier = WifiNetworkSpecifier.Builder().setSsid(ssid).build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            // The board's access point has no internet; without this the system would not
            // offer it as able to satisfy the request.
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (cont.isActive) cont.resume(network)
            }

            override fun onUnavailable() {
                if (cont.isActive) cont.resumeWithException(IOException("The device's Wi-Fi was not joined."))
            }
        }
        keepCallback(callback)
        cm.requestNetwork(request, callback)
        cont.invokeOnCancellation { runCatching { cm.unregisterNetworkCallback(callback) } }
    }

    /**
     * Hand the board its settings over its captive-portal save endpoint, on the access-point
     * network specifically (it has no internet, so it must be the bound network, not whichever
     * one the phone would otherwise pick).
     *
     * The firmware reboots as soon as it has saved, so a dropped read after the body is sent is
     * expected and counts as delivered; only failing to reach the board at all is a real error.
     */
    @Throws(IOException::class)
    private fun postWifiSave(network: Network, form: ProvisionUiState.Form) {
        val url = URL("http://192.168.4.1/wifisave")
        val fields = buildMap {
            put("s", form.ssid)
            put("p", form.password)
            // Empty email/password tell the firmware to authenticate with the device token.
            put("device_token", deviceToken)
            if (kind.needsName) put("beacon_name", form.beaconName)
        }
        val body = fields.entries.joinToString("&") { (k, v) ->
            "$k=" + URLEncoder.encode(v, "UTF-8")
        }

        val conn = (network.openConnection(url) as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = HTTP_CONNECT_TIMEOUT_MS
            readTimeout = HTTP_READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            // Prod the connection so the request is actually sent. The board may answer or may
            // reboot first; either way the settings are now on it.
            runCatching { conn.responseCode }
        } finally {
            conn.disconnect()
        }
    }

    private fun messageForExchangeError(errorBody: String): String {
        val error = runCatching { JSONObject(errorBody).optString("error") }.getOrDefault("")
        return when (error) {
            "expired_ticket", "invalid_ticket" ->
                "This setup link has expired. Go back to the app and tap Add again."
            else -> "Couldn't verify your setup link. Go back to the app and tap Add again."
        }
    }

    /** The exchange said no — the ticket was unknown, already used, or expired. */
    private class TicketRejected(message: String) : Exception(message)

    private companion object {
        const val HTTP_CONNECT_TIMEOUT_MS = 10_000
        const val HTTP_READ_TIMEOUT_MS = 15_000
        const val JOIN_TIMEOUT_MS = 60_000L
    }
}
