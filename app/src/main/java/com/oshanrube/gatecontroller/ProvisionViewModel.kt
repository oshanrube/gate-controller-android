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
import org.json.JSONArray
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

/** One access point the board can see, from its /scan endpoint. Strongest first in the list. */
data class WifiNetwork(val ssid: String, val rssi: Int, val secure: Boolean)

/** What the screen is showing. One flow, driven entirely by the view model. */
sealed interface ProvisionUiState {
    /** Trading the ticket for the board's credential, before anything is shown to fill in. */
    data object Preparing : ProvisionUiState

    /** Picking the Wi-Fi the board should join (and naming a beacon). The networks are the
     *  ones the board itself can see; the list is empty when the scan could not be read, and
     *  the name can still be typed in by hand. */
    data class Form(
        val kind: DeviceKind,
        val networks: List<WifiNetwork> = emptyList(),
        val scanFailed: Boolean = false,
        val ssid: String = "",
        val password: String = "",
        val beaconName: String = "",
        val error: String? = null,
    ) : ProvisionUiState

    /** Joining the board's access point, scanning, or handing it its settings. */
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
 *   2. join the board's own access point and ask it which Wi-Fi networks it can see;
 *   3. let the user pick one of those networks (or type a hidden one) and give the password;
 *   4. POST those settings, plus the device token, to the firmware's captive-portal save
 *      endpoint over the access-point network we are already on.
 *
 * The board's access point is joined once, up front, and held until the settings are sent, so
 * the scan and the save both run over it without joining twice.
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

    // The board's access point, held from the first join until the settings are sent so the
    // scan and the save share one connection. Released on success, on a dead end, and when the
    // screen goes away.
    private var boundNetwork: Network? = null
    private var boundCallback: ConnectivityManager.NetworkCallback? = null

    private val connectivity: ConnectivityManager
        get() = getApplication<Application>().getSystemService(ConnectivityManager::class.java)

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

    fun onNetworkPick(network: WifiNetwork) = updateForm { it.copy(ssid = network.ssid, error = null) }
    fun onSsidChange(value: String) = updateForm { it.copy(ssid = value, error = null) }
    fun onPasswordChange(value: String) = updateForm { it.copy(password = value, error = null) }
    fun onBeaconNameChange(value: String) = updateForm { it.copy(beaconName = value, error = null) }

    private inline fun updateForm(transform: (ProvisionUiState.Form) -> ProvisionUiState.Form) {
        val current = _state.value
        if (current is ProvisionUiState.Form) _state.value = transform(current)
    }

    /** Validates the form and runs the send over the held access-point connection. */
    fun submit() {
        val form = _state.value as? ProvisionUiState.Form ?: return

        if (form.ssid.isBlank()) {
            _state.value = form.copy(error = "Choose a Wi-Fi network, or type its name.")
            return
        }
        if (kind.needsName && form.beaconName.isBlank()) {
            _state.value = form.copy(error = "Give this beacon a name.")
            return
        }

        viewModelScope.launch { joinAndSend(form) }
    }

    /** Scan again, keeping whatever the user has already typed. */
    fun rescan() {
        val form = _state.value as? ProvisionUiState.Form ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        viewModelScope.launch { connectAndScan(form) }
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

            connectAndScan(null)
        } catch (expired: TicketRejected) {
            _state.value = ProvisionUiState.Failed(expired.message!!)
        } catch (io: IOException) {
            _state.value = ProvisionUiState.Failed(
                "Couldn't reach the server to check your setup link. Check your connection and "
                    + "try again from the app.",
            )
        }
    }

    /**
     * Join the board's access point (if not already on it) and read the networks it can see.
     * On success shows the picker; if the scan can't be read the picker is shown empty, with a
     * note, so the network name can still be typed by hand. [keep] carries forward anything the
     * user already entered (used by a rescan); null starts a fresh form.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun connectAndScan(keep: ProvisionUiState.Form?) {
        _state.value = ProvisionUiState.Working("Connecting to the ${kind.label}…")
        try {
            val network = ensureBoardNetwork()

            _state.value = ProvisionUiState.Working("Looking for networks…")
            val networks = withContext(Dispatchers.IO) {
                runCatching { getScan(network) }.getOrDefault(emptyList())
            }

            val base = keep ?: ProvisionUiState.Form(kind = kind)
            _state.value = base.copy(
                networks = networks,
                scanFailed = networks.isEmpty(),
                error = null,
            )
        } catch (timeout: TimeoutCancellationException) {
            onConnectFailed(keep)
        } catch (io: IOException) {
            onConnectFailed(keep)
        } catch (security: SecurityException) {
            // A packaging problem rather than anything the user can retry, so it is a dead end.
            releaseBoard()
            _state.value = ProvisionUiState.Failed(PERMISSION_ERROR)
        }
    }

    private fun onConnectFailed(keep: ProvisionUiState.Form?) {
        // The join itself failed, so let go of any half-open request; submit will try again.
        releaseBoard()
        val base = keep ?: ProvisionUiState.Form(kind = kind)
        _state.value = base.copy(
            networks = emptyList(),
            scanFailed = true,
            error = "Couldn't connect to the ${kind.label}. Make sure it is powered on and in "
                + "setup mode, then tap Rescan.",
        )
    }

    private suspend fun joinAndSend(form: ProvisionUiState.Form) {
        // Guarded for the lint flow analysis as much as for safety: the form is only ever shown
        // on Android 10+ (exchangeTicket turns older phones away), but the join below calls
        // Q-level APIs, so the guard has to be where the call is.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            _state.value = form.copy(error = "Setting a device up from the app needs Android 10 or newer.")
            return
        }

        _state.value = ProvisionUiState.Working("Sending settings to the ${kind.label}…")
        try {
            // Reuse the access point we scanned over; if that was lost, join it now.
            val network = ensureBoardNetwork()
            withContext(Dispatchers.IO) { postWifiSave(network, form) }

            releaseBoard()
            _state.value = ProvisionUiState.Done
        } catch (timeout: TimeoutCancellationException) {
            _state.value = form.copy(
                error = "Couldn't connect to the ${kind.label}. Make sure it is powered on and in "
                    + "setup mode, then try again.",
            )
        } catch (io: IOException) {
            _state.value = form.copy(
                error = "Couldn't send the settings to the ${kind.label}. Make sure you are still "
                    + "on its Wi-Fi network, then try again.",
            )
        } catch (security: SecurityException) {
            _state.value = ProvisionUiState.Failed(PERMISSION_ERROR)
        }
    }

    /** The board's access point, joining it if we are not already holding it. */
    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun ensureBoardNetwork(): Network {
        boundNetwork?.let { return it }
        val network = withTimeout(JOIN_TIMEOUT_MS) {
            requestBoardNetwork(connectivity, kind.apSsid) { boundCallback = it }
        }
        boundNetwork = network
        return network
    }

    /** Hand the board's access point back so the phone returns to its normal network. */
    private fun releaseBoard() {
        boundCallback?.let { cb -> runCatching { connectivity.unregisterNetworkCallback(cb) } }
        boundCallback = null
        boundNetwork = null
    }

    override fun onCleared() {
        releaseBoard()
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
     * Read the board's /scan endpoint over the access-point network (it has no internet, so it
     * must be the bound network). Returns the visible networks, strongest first.
     */
    @Throws(IOException::class)
    private fun getScan(network: Network): List<WifiNetwork> {
        val url = URL("http://192.168.4.1/scan")
        val conn = (network.openConnection(url) as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = HTTP_CONNECT_TIMEOUT_MS
            readTimeout = HTTP_READ_TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
        }
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                throw IOException("Scan request answered ${conn.responseCode}.")
            }
            val arr = JSONArray(conn.inputStream.readBytes().toString(Charsets.UTF_8))
            val out = ArrayList<WifiNetwork>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                val ssid = item.optString("ssid")
                if (ssid.isBlank()) continue
                out.add(
                    WifiNetwork(
                        ssid = ssid,
                        rssi = item.optInt("rssi", -100),
                        secure = item.optBoolean("secure", true),
                    ),
                )
            }
            out.sortByDescending { it.rssi }
            return out
        } finally {
            conn.disconnect()
        }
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
        const val PERMISSION_ERROR = "This app is missing a permission it needs to join the " +
            "device's Wi-Fi. Please update the app and try again."
    }
}
