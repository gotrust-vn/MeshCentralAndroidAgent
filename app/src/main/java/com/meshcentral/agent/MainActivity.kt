package com.meshcentral.agent

//import com.google.firebase.iid.FirebaseInstanceId
import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.RestrictionsManager
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.Base64
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONObject
import org.spongycastle.asn1.x500.X500Name
import org.spongycastle.cert.X509v3CertificateBuilder
import org.spongycastle.cert.jcajce.JcaX509CertificateConverter
import org.spongycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.spongycastle.jce.provider.BouncyCastleProvider
import org.spongycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Security
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.Random
import kotlin.math.absoluteValue


// You can hardcode a server connection string into this application by setting this string.
// Make sure to replace all $ with \$ if your link string contains the $ character
// Once set, the resulting APK will be hard coded and users can't unset this value.
val hardCodedServerLink : String? = null
//val hardCodedServerLink : String? = "mc://central.mesh.meshcentral.com,2ZNi1e2Lrqi\$nnQ7NLJCJWNwxGD9ZstiNzxs\$LIE1tcHQD45bPDvbcKzpC9zUTX9,7b4b43cdad850135f36ab31124b52e47c167fba055ce800267a4dc89fe0e581c"

// User interface values
var g_mainActivity : MainActivity? = null
var mainFragment : MainFragment? = null
var scannerFragment : ScannerFragment? = null
var webFragment : WebViewFragment? = null
var authFragment : AuthFragment? = null
var settingsFragment: SettingsFragment? = null
var visibleScreen : Int = 1

// Server connection values
var serverLink : String? = null
var meshAgent : MeshAgent? = null
var agentCertificate : X509Certificate? = null
var agentCertificateKey : PrivateKey? = null
var pageUrl : String? = null
var cameraPresent : Boolean = false
var pendingActivities : ArrayList<PendingActivityData> = ArrayList<PendingActivityData>()
var pushMessagingToken : String? = null
var g_autoConnect : Boolean = true
var g_autoConsent : Boolean = false
var g_userDisconnect : Boolean = false // Indicate user initiated disconnection
var g_retryTimer: CountDownTimer? = null

// Remote desktop values
var g_ScreenCaptureService : ScreenCaptureService? = null
var g_pendingProjectionRequest : Boolean = false
var g_pendingProjectionSince : Long = 0 // uptime (ms) when the pending request was made
var g_mainActivityResumed : Boolean = false // true only while MainActivity is in the foreground
var g_lastBringToFront : Long = 0 // uptime (ms) of the last attempt to bring the app to the foreground

// True when at least one remote desktop viewer is connected and waiting for the screen.
fun hasWaitingDesktopTunnel() : Boolean {
    return meshAgent?.tunnels?.any { (it.state == 2) && (it.usage == 2) && (it._webSocket != null) } == true
}

// Bring the app to the foreground using the accessibility service (it is allowed to start
// activities from the background). onResume() then re-requests the screen projection.
fun bringAppToFront() : Boolean {
    val ctx: Context = g_AccessibilityService ?: return false
    return try {
        val i = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: return false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        ctx.startActivity(i)
        true
    } catch (e: Exception) {
        println("bringAppToFront failed: $e")
        false
    }
}

// Entry point for anybody (agent, tunnel, watchdog) that needs the screen capture to start.
// Safe to call when the activity is destroyed or in the background.
fun requestScreenProjection() {
    val act = g_mainActivity
    if (act != null && !act.isFinishing && !act.isDestroyed) act.startProjection()
    else bringAppToFront()
}
var g_desktop_imageType : Int = 1
var g_desktop_compressionLevel : Int = 40
var g_desktop_scalingLevel : Int = 1024
var g_desktop_frameRateLimiter : Int = 100

// Two-factor authentication values
var g_auth_url : Uri? = null

class MainActivity : AppCompatActivity() {
    var alert : AlertDialog? = null
    lateinit var notificationChannel: NotificationChannel
    lateinit var notificationManager: NotificationManager
    lateinit var builder: Notification.Builder
    private var agentWakeLock: PowerManager.WakeLock? = null
    private var agentWifiLock: WifiManager.WifiLock? = null

    init {
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        Security.insertProviderAt(BouncyCastleProvider(), 1)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        g_mainActivity = this
        // On fresh launch (not config change), stop any lingering foreground service so
        // startProjection() can show the consent dialog for the new connection.
        if (savedInstanceState == null && g_ScreenCaptureService != null) {
            startService(ScreenCaptureService.getStopIntent(this))
            g_ScreenCaptureService = null
        }
        val sharedPreferences = getSharedPreferences("meshagent", Context.MODE_PRIVATE)

        // Global crash handler — saves stack trace and shows it on next launch
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, ex ->
            try {
                val trace = android.util.Log.getStackTraceString(ex)
                sharedPreferences.edit().putString("last_crash", "[${thread.name}] ${ex}\n$trace").apply()
            } catch (_: Exception) {}
            defaultHandler?.uncaughtException(thread, ex)
        }

        // Show last crash log if present
        val lastCrash = sharedPreferences.getString("last_crash", null)
        if (lastCrash != null) {
            sharedPreferences.edit().remove("last_crash").apply()
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                try {
                    val dlg = android.app.AlertDialog.Builder(this)
                    dlg.setTitle("Last crash log")
                    val tv = android.widget.TextView(this).apply {
                        text = lastCrash
                        setPadding(32, 32, 32, 32)
                        setTextIsSelectable(true)
                        textSize = 10f
                    }
                    val sv = android.widget.ScrollView(this).apply { addView(tv) }
                    dlg.setView(sv)
                    dlg.setPositiveButton("OK") { d, _ -> d.dismiss() }
                    dlg.show()
                } catch (_: Exception) {}
            }, 800)
        }

        if (hardCodedServerLink != null) {
            serverLink = hardCodedServerLink
        } else {
            val mdmLink = getMdmServerLink()
            if (mdmLink != null) {
                serverLink = mdmLink
                sharedPreferences.edit().putString("qrmsh", mdmLink).apply()
            } else {
                serverLink = sharedPreferences?.getString("qrmsh", null)
            }
        }

        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        //var toolbar = g_mainActivity?.findViewById<androidx.appcompat.widget.Toolbar>(R.id.toolbar)
        setSupportActionBar(findViewById(R.id.toolbar))

        // Setup notification manager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        // Register to get battery events
        val intentFilter = IntentFilter()
        intentFilter.addAction(Intent.ACTION_POWER_CONNECTED)
        intentFilter.addAction(Intent.ACTION_POWER_DISCONNECTED)
        intentFilter.addAction(Intent.ACTION_BATTERY_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(batteryInfoReceiver, intentFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(batteryInfoReceiver, intentFilter)
        }

        // FEATURE_CAMERA_ANY checks hardware declaration, no camera permission needed.
        // Camera2 cameraIdList returns empty on Android 14+ when permission not yet granted,
        // which would incorrectly set cameraPresent=false on phones with a real camera.
        cameraPresent = try {
            applicationContext.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)
        } catch (e: Exception) {
            false
        }

        //val fcmId = FirebaseInstallations.getInstance().id
        val fcmToken = FirebaseMessaging.getInstance().token
        fcmToken.addOnSuccessListener(this) { tokenString ->
            pushMessagingToken = tokenString
        }

        /*
        FirebaseInstanceId.getInstance().instanceId.addOnSuccessListener(this
        ) { instanceIdResult ->
            pushMessagingToken = instanceIdResult.token
            //println("messagingToken: $pushMessagingToken")
        }
        */

        // See if we there open by a notification with a URL
        var intentUrl : String? = intent.getStringExtra("url")
        //println("Main Activity Create URL: $intentUrl")
        if (intentUrl != null) {
            intent.removeExtra("url")
            if (intentUrl.lowercase().startsWith("2fa://")) {
                // if there is no server link, ignore this
                if (serverLink != null) {
                    // This activity was created by a 2FA message
                    g_auth_url = Uri.parse(intentUrl)
                    // If not connected, connect to the server now.
                    if (meshAgent == null) {
                        toggleAgentConnection(false);
                    } else {
                        // Switch to 2FA auth screen
                        if (mainFragment != null) {
                            mainFragment?.moveToAuthPage()
                        }
                    }

                }
            } else if (intentUrl.lowercase().startsWith("http://") || intentUrl.lowercase().startsWith("https://")) {
                // Open an HTTP or HTTPS URL.
                var getintent: Intent = Intent(Intent.ACTION_VIEW, Uri.parse(intentUrl));
                startActivity(getintent);
            }
        }

        // Activate the settings
        settingsChanged()
        if (g_autoConnect && !g_userDisconnect && (meshAgent == null)) {
            toggleAgentConnection(false)
        }
    }

    private fun sendConsoleMessage(msg: String) {
        if (meshAgent != null) { meshAgent?.sendConsoleResponse(msg, null) }
    }

    private val batteryInfoReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (meshAgent != null) { meshAgent?.batteryStateChanged(intent) }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        // Inflate the menu; this adds items to the action bar if it is present.
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        var item1 = menu.findItem(R.id.action_setup_server);
        item1.isVisible = (visibleScreen == 1) && (hardCodedServerLink == null);
        item1.isEnabled = cameraPresent;
        var item2 = menu.findItem(R.id.action_clear_server);
        item2.isVisible = (visibleScreen == 1) && (serverLink != null) && (hardCodedServerLink == null);
        var item3 = menu.findItem(R.id.action_close);
        item3.isVisible = (visibleScreen != 1);
        var item4 = menu.findItem(R.id.action_sharescreen);
        item4.isVisible = false // (g_ScreenCaptureService == null) && (meshAgent != null) && (meshAgent!!.state == 3)
        var item5 = menu.findItem(R.id.action_stopscreensharing);
        item5.isVisible = (g_ScreenCaptureService != null)
        var item6 = menu.findItem(R.id.action_manual_setup_server);
        item6.isVisible = (visibleScreen == 1) && (serverLink == null) && (hardCodedServerLink == null)
        var item7 = menu.findItem(R.id.action_testAuth);
        item7.isVisible = false //(visibleScreen == 1) && (serverLink != null);
        var item8 = menu.findItem(R.id.action_settings);
        item8.isVisible = (visibleScreen == 1);
        var item9 = menu.findItem(R.id.action_enablepushauthentication);
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            item9.isVisible = (notificationManager.areNotificationsEnabled() == false)
        } else {
            item9.isVisible = false
        }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        // Handle action bar item clicks here. The action bar will
        // automatically handle clicks on the Home/Up button, so long
        // as you specify a parent activity in AndroidManifest.xml.

        if ((item.itemId == R.id.action_setup_server) && (hardCodedServerLink == null)) {
            // Move to QR code reader if a camera is present
            if ((mainFragment != null) && cameraPresent) mainFragment?.moveToScanner()
        }

        if ((item.itemId == R.id.action_clear_server) && (hardCodedServerLink == null)) {
            // Remove the server
            confirmServerClear()
        }

        if (item.itemId == R.id.action_close) {
            // Close
            returnToMainScreen()
        }

        if (item.itemId == R.id.action_sharescreen) {
            // Start projection
            startProjection()
        }

        if (item.itemId == R.id.action_stopscreensharing) {
            // Stop projection
            stopProjection()
        }

        if ((item.itemId == R.id.action_manual_setup_server) && (hardCodedServerLink == null)) {
            // Manually setup the server pairing
            promptForServerLink()
        }

        if (item.itemId == R.id.action_testAuth) {
            // Move to authentication screen
            if (mainFragment != null) mainFragment?.moveToAuthPage()
        }

        if (item.itemId == R.id.action_settings) {
            // Move to settings screen
            if (mainFragment != null) mainFragment?.moveToSettingsPage()
        }

        if (item.itemId == R.id.action_enablepushauthentication) {
            // Ask to Enable Push Notifications for Push Authentication
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            intent.putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            startActivity(intent)
        }

        return when(item.itemId) {
            R.id.action_setup_server -> true
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(mdmConfigReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(mdmConfigReceiver, filter)
        }
    }

    override fun onResume() {
        super.onResume()
        g_mainActivity = this
        g_mainActivityResumed = true
        // Poll MDM config on every resume in case broadcast was missed while in background
        val mdmLink = getMdmServerLink()
        if (mdmLink != null && mdmLink != serverLink && hardCodedServerLink == null) {
            setMeshServerLink(mdmLink)
        }
        // If autoConsent is on, agent is connected, but screen capture never started and
        // no dialog is currently pending — retry startProjection() now that we are in the
        // foreground and the accessibility service should be ready to auto-click.
        // (startProjection() itself ignores a request that is still genuinely pending.)
        if ((g_autoConsent || hasWaitingDesktopTunnel()) && meshAgent?.state == 3 && g_ScreenCaptureService == null) {
            startProjection()
        }
    }

    override fun onPause() {
        g_mainActivityResumed = false
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        try { unregisterReceiver(mdmConfigReceiver) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        // Only clear the global if it still points to us (a newer instance may already be active)
        if (g_mainActivity === this) { g_mainActivity = null; g_mainActivityResumed = false }
        if (alert != null) {
            alert?.dismiss()
            alert = null
        }
        releaseAgentLocks()
        super.onDestroy()
    }

    private fun acquireAgentLocks() {
        try {
            if (agentWakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                agentWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MeshAgent:WakeLock")
                agentWakeLock?.setReferenceCounted(false)
            }
            if (agentWakeLock?.isHeld == false) agentWakeLock?.acquire()
        } catch (_: Exception) {}

        try {
            if (agentWifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                @Suppress("DEPRECATION")
                agentWifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL, "MeshAgent:WifiLock")
                agentWifiLock?.setReferenceCounted(false)
            }
            if (agentWifiLock?.isHeld == false) agentWifiLock?.acquire()
        } catch (_: Exception) {}
    }

    private fun releaseAgentLocks() {
        try { if (agentWakeLock?.isHeld == true) agentWakeLock?.release() } catch (_: Exception) {}
        try { if (agentWifiLock?.isHeld == true) agentWifiLock?.release() } catch (_: Exception) {}
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        println("onActivityResult, requestCode: $requestCode, resultCode: $resultCode, data: ${data.toString()}")
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == MainActivity.Companion.REQUEST_CODE) {
            g_pendingProjectionRequest = false
            if (resultCode == RESULT_OK) {
                startService(com.meshcentral.agent.ScreenCaptureService.getStartIntent(this, resultCode, data))
                if (meshAgent?.tunnels?.getOrNull(0) != null) {
                    val json = JSONObject()
                    json.put("type", "console")
                    json.put("msg", null)
                    json.put("msgid", 0)
                    meshAgent!!.tunnels[0].sendCtrlResponse(json)
                }
                return
            } else {
                // With autoConsent, a CANCELED result means the dialog was dismissed
                // automatically (e.g. replaced by a retry dialog) — don't stop the tunnel.
                // Only stop the tunnel when the user explicitly denies without autoConsent.
                if (!g_autoConsent && meshAgent?.tunnels?.getOrNull(0) != null) {
                    val json = JSONObject()
                    json.put("type", "console")
                    json.put("msg", "denied")
                    json.put("msgid", 2)
                    meshAgent!!.tunnels[0].sendCtrlResponse(json)
                    meshAgent!!.tunnels[0].Stop()
                }
                return
            }
        }

        var pad : PendingActivityData? = null
        for (b in pendingActivities) { if (b.id == requestCode) { pad = b } }

        if (pad != null) {
            if (resultCode == Activity.RESULT_OK) {
                println("Approved: ${pad.url}, ${pad.where}, ${pad.args}")
                pad.tunnel.deleteFileEx(pad)
            } else {
                println("Denied: ${pad.url}, ${pad.where}, ${pad.args}")
                pad.tunnel.deleteFileEx(pad)
            }
            pendingActivities.remove(pad)
        }
    }

    fun setMeshServerLink(x: String?) {
        if ((serverLink == x) || (hardCodedServerLink != null)) return
        if (meshAgent != null) { meshAgent?.Stop(); meshAgent = null }
        // Stop old screen capture and immediately clear reference so startProjection() can
        // fire for the new server without seeing the old service as still running.
        if (g_ScreenCaptureService != null) {
            startService(ScreenCaptureService.getStopIntent(this))
            g_ScreenCaptureService = null
        }
        serverLink = x
        val sharedPreferences = getSharedPreferences("meshagent", Context.MODE_PRIVATE)
        sharedPreferences.edit().putString("qrmsh", x).apply()
        mainFragment?.refreshInfo()
        g_userDisconnect = false
        if (g_autoConnect) { toggleAgentConnection(false) }
    }

    // Open a URL in the web view fragment
    fun openUrl(xpageUrl: String) : Boolean {
        if (visibleScreen == 2) return false
        pageUrl = xpageUrl;
        if (visibleScreen == 1) {
            if (mainFragment != null) mainFragment?.moveToWebPage(xpageUrl)
        } else {
            this.runOnUiThread {
                if (webFragment != null) webFragment?.navigate(xpageUrl)
            }
        }
        return true
    }

    fun returnToMainScreen() {
        this.runOnUiThread {
            if (visibleScreen == 2) {
                if (scannerFragment != null) scannerFragment?.exit()
            } else if (visibleScreen == 3) {
                if (webFragment != null) webFragment?.exit()
            } else if (visibleScreen == 4) {
                if (authFragment != null) authFragment?.exit()
            } else if (visibleScreen == 5) {
                if (settingsFragment != null) settingsFragment?.exit()
            }
        }
    }

    fun agentStateChanged() {
        this.runOnUiThread {
            if ((meshAgent != null) && (meshAgent?.state == 0)) {
                meshAgent = null
                releaseAgentLocks()
            }
            if (((meshAgent != null) && (meshAgent?.state == 2)) || (g_userDisconnect) || (!g_autoConnect)) stopRetryTimer()
            else if ((meshAgent == null) && (!g_userDisconnect) && (g_autoConnect) && (g_retryTimer == null)) startRetryTimer()
            // Auto-start screen capture as soon as agent connects when autoConsent is on
            if (g_autoConsent && meshAgent?.state == 3) startProjection()
            if (meshAgent?.state == 3) acquireAgentLocks()
            mainFragment?.refreshInfo()
        }
    }

    fun refreshInfo() {
        this.runOnUiThread {
            mainFragment?.refreshInfo()
        }
    }

    fun confirmServerClear() {
        if (hardCodedServerLink != null) return
        if (alert != null) {
            alert?.dismiss()
            alert = null
        }
        val builder = AlertDialog.Builder(this)
        builder.setTitle("MeshCentral Server")
        builder.setMessage(getString(R.string.clear_server_setup))
        builder.setPositiveButton(android.R.string.ok) { _, _ ->
            this.setMeshServerLink(null)
        }
        builder.setNeutralButton(android.R.string.cancel) { _, _ -> }
        alert = builder.show()
    }

    fun showAlertMessage(title: String, msg: String) {
        if (alert != null) {
            alert?.dismiss()
            alert = null
        }
        this.runOnUiThread {
            val builder = AlertDialog.Builder(this)
            builder.setTitle(title)
            builder.setMessage(msg)
            builder.setPositiveButton(android.R.string.ok) { _, _ -> run {} }
            alert = builder.show()
        }
    }

    fun showToastMessage(msg: String) {
        this.runOnUiThread {
            var toast = Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_LONG)
            toast?.setGravity(Gravity.CENTER, 0, 300)
            toast?.show()
        }
    }

    fun getServerHost() : String? {
        if (serverLink == null) return null
        var x : List<String> = serverLink!!.split(',')
        var serverHost = x[0]
        return serverHost.substring(5)
    }

    fun getServerHash() : String? {
        if (serverLink == null) return null
        var x : List<String> = serverLink!!.split(',')
        return x[1]
    }

    fun getDevGroup() : String? {
        if (serverLink == null) return null
        var x : List<String> = serverLink!!.split(',')
        return x[2]
    }

    fun isAgentDisconnected() : Boolean {
        return (meshAgent == null)
    }

    private fun requestAllPermissions() {
        val permissions = mutableListOf<String>()

        // Check and add notification permission if necessary
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_DENIED) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        // Check and add external storage permissions if necessary
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_DENIED) {
                permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_DENIED) {
                permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_DENIED) {
                permissions.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_DENIED) {
                permissions.add(Manifest.permission.READ_MEDIA_IMAGES)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_DENIED) {
                permissions.add(Manifest.permission.READ_MEDIA_VIDEO)
            }
        }

        // Request all permissions at once if there are any to request
        if (permissions.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, permissions.toTypedArray(), REQUEST_ALL_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_ALL_PERMISSIONS) {
            permissions.forEachIndexed { index, permission ->
                if (grantResults[index] == PackageManager.PERMISSION_DENIED) {
                    // Handle each denied permission if necessary
                }
            }
        }
    }

    fun toggleAgentConnection(userInitiated : Boolean) {
        //println("toggleAgentConnection")
        if ((meshAgent == null) && (serverLink != null)) {
            // Create and connect the agent
            requestAllPermissions();
            if (agentCertificate == null) {
                val sharedPreferences = getSharedPreferences("meshagent", Context.MODE_PRIVATE)
                var certb64 : String? = sharedPreferences?.getString("agentCert", null)
                var keyb64 : String? = sharedPreferences?.getString("agentKey", null)
                if ((certb64 == null) || (keyb64 == null)) {
                    //println("Generating new certificates...")

                    // Generate an RSA key pair
                    val keyGen = KeyPairGenerator.getInstance("RSA")
                    keyGen.initialize(2048, SecureRandom())
                    val keypair = keyGen.generateKeyPair()

                    // Generate Serial Number
                    var serial : BigInteger = BigInteger("12345678");
                    try { serial = BigInteger.valueOf(Random().nextInt().toLong().absoluteValue) } catch (ex: Exception) {}

                    // Create self signed certificate
                    val builder: X509v3CertificateBuilder = JcaX509v3CertificateBuilder(
                            X500Name("CN=android.agent.meshcentral.com"), // issuer authority
                            serial, // serial number of certificate
                            Date(System.currentTimeMillis() - 86400000L * 365), // start of validity
                            Date(253402300799000L), // end of certificate validity
                            X500Name("CN=android.agent.meshcentral.com"), // subject name of certificate
                            keypair.public) // public key of certificate
                    agentCertificate = JcaX509CertificateConverter().setProvider("SC").getCertificate(builder
                            .build(JcaContentSignerBuilder("SHA256withRSA").build(keypair.private))) // Private key of signing authority , here it is self signed
                    agentCertificateKey = keypair.private

                    // Save the certificate and key
                    sharedPreferences?.edit()?.putString("agentCert", Base64.encodeToString(agentCertificate?.encoded, Base64.DEFAULT))?.apply()
                    sharedPreferences?.edit()?.putString("agentKey", Base64.encodeToString(agentCertificateKey?.encoded, Base64.DEFAULT))?.apply()
                } else {
                    //println("Loading certificates...")
                    agentCertificate = CertificateFactory.getInstance("X509").generateCertificate(
                            ByteArrayInputStream(Base64.decode(certb64, Base64.DEFAULT))
                    ) as X509Certificate
                    val keySpec = PKCS8EncodedKeySpec(Base64.decode(keyb64, Base64.DEFAULT))
                    agentCertificateKey = KeyFactory.getInstance("RSA").generatePrivate(keySpec)
                }
                //println("Cert: ${agentCertificate.toString()}")
                //println("XKey: ${agentCertificateKey.toString()}")
            }

            if (!userInitiated) {
                meshAgent = MeshAgent(this, getServerHost()!!, getServerHash()!!, getDevGroup()!!)
                meshAgent?.Start()
            } else {
                if (g_autoConnect) {
                    if (g_userDisconnect) {
                        // We are not trying to connect, switch to connecting
                        g_userDisconnect = false
                        meshAgent =
                            MeshAgent(this, getServerHost()!!, getServerHash()!!, getDevGroup()!!)
                        meshAgent?.Start()
                    } else {
                        // We are trying to connect, switch to not trying
                        g_userDisconnect = true
                    }
                } else {
                    // We are not in auto connect mode, try to connect
                    g_userDisconnect = true
                    meshAgent =
                        MeshAgent(this, getServerHost()!!, getServerHash()!!, getDevGroup()!!)
                    meshAgent?.Start()
                }
            }
        } else if (meshAgent != null) {
            if (userInitiated) {
                g_userDisconnect = true
                if (!g_autoConsent) stopProjection()
            }
            meshAgent?.Stop()
            meshAgent = null
            releaseAgentLocks()
        }
        mainFragment?.refreshInfo()
    }

    fun showNotification(title: String?, body: String?, url: String?) {
        //println("showNotification: $title, $body")

        val intent = Intent(this, MainActivity::class.java)
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (url != null) { intent.putExtra("url", url); }
        val pendingIntent: PendingIntent
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            pendingIntent =
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        } else {
            pendingIntent =
                PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationChannel = NotificationChannel(getString(R.string.default_notification_channel_id), "MeshCentral Agent Channel", NotificationManager.IMPORTANCE_DEFAULT)
            notificationChannel.lightColor = Color.BLUE
            notificationChannel.enableVibration(true)
            notificationManager.createNotificationChannel(notificationChannel)
            builder = Notification.Builder(this, getString(com.meshcentral.agent.R.string.default_notification_channel_id))
                .setSmallIcon(R.drawable.ic_message)
                .setContentTitle(title)
                .setContentText(body)
                .setAutoCancel(true)
                //.setLargeIcon(BitmapFactory.decodeResource(resources, R.mipmap.ic_launcher))
                .setContentIntent(pendingIntent)
        }

        // Add notification
        notificationManager.notify(0, builder.build())
    }

    fun isMshStringValid(x: String):Boolean {
        if (x.startsWith("mc://") == false)  return false
        var xs = x.split(',')
        if (xs.count() < 3) return false
        if (xs[0].length < 8) return false
        if (xs[1].length < 3) return false
        if (xs[2].length < 3) return false
        if (xs[0].indexOf('.') == -1) return false
        return true
    }

    // Show alert asking for server pairing link
    fun promptForServerLink() {
        if (hardCodedServerLink != null) return
        val builder: AlertDialog.Builder = AlertDialog.Builder(this)
        builder.setTitle(getString(R.string.server_pairing_link))

        // Set up the input
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_TEXT
        builder.setView(input)

        // Set up the buttons
        builder.setPositiveButton(android.R.string.ok) { _, _ ->
            var link = input.text.toString()
            println("LINK: $link")
            if (isMshStringValid(link)) {
                setMeshServerLink(link)
            } else {
                indicateInvalidLink()
            }
        }
        builder.setNegativeButton(android.R.string.cancel) { dialog, _ -> dialog.cancel() }
        builder.show()
    }

    // Show alert that server pairing link is invalid
    fun indicateInvalidLink() {
        val builder: AlertDialog.Builder = AlertDialog.Builder(this)
        builder.setTitle(getString(R.string.invalid_server_pairing_link))

        // Set up the buttons
        builder.setPositiveButton(android.R.string.ok) { dialog, _ -> dialog.cancel() }
        builder.show()
    }

    // Start screen sharing
    fun startProjection() {
        // Always run on the UI thread: callers include websocket threads, and the pending-flag
        // logic below must be serialized.
        runOnUiThread { startProjectionOnUi() }
    }

    private fun startProjectionOnUi() {
        if ((g_ScreenCaptureService != null) || (meshAgent == null) || (meshAgent!!.state != 3)) return

        // A stale instance (e.g. recreated activity) must not show the dialog: forward to the live one.
        val cur = g_mainActivity
        if (cur !== this) {
            if (cur != null && !cur.isFinishing && !cur.isDestroyed) cur.startProjection() else bringAppToFront()
            return
        }

        val now = android.os.SystemClock.elapsedRealtime()
        if (g_pendingProjectionRequest) {
            // The consent dialog may never have appeared / been answered (e.g. right after an APK
            // update the accessibility service is not bound yet, or the activity was started from
            // background). Without a timeout the flag stays true forever and capture never starts.
            if (now - g_pendingProjectionSince < 12000) return
            println("startProjection: pending request is stale, retrying")
            g_pendingProjectionRequest = false
        }

        // Activity is in the background: starting the consent dialog from here can be silently
        // blocked by Android. Bring the app to the front first; onResume() will call us again.
        // If that did not work within a few seconds, fall through and try directly.
        if (!g_mainActivityResumed && (now - g_lastBringToFront > 6000)) {
            g_lastBringToFront = now
            if (bringAppToFront()) return
        }

        g_pendingProjectionRequest = true
        g_pendingProjectionSince = now
        g_AccessibilityService?.startAutoAcceptPolling() // also resets the dialog state machine
        try {
            val mProjectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(mProjectionManager.createScreenCaptureIntent(), MainActivity.Companion.REQUEST_CODE)
        } catch (e: Exception) {
            println("startProjection: unable to start consent dialog: $e")
            g_pendingProjectionRequest = false
        }
    }

    // Stop screen sharing
    fun stopProjection() {
        if (g_ScreenCaptureService == null) return
        startService(com.meshcentral.agent.ScreenCaptureService.getStopIntent(this))
    }

    fun settingsChanged() {
        this.runOnUiThread {
            val pm: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(this)
            // Migrate old installs that had default=false: force both to true once
            if (!pm.contains("pref_defaults_migrated")) {
                pm.edit()
                    .putBoolean("pref_autoconnect", true)
                    .putBoolean("pref_autoconsent", true)
                    .putBoolean("pref_defaults_migrated", true)
                    .apply()
            }
            g_autoConnect = pm.getBoolean("pref_autoconnect", true)
            g_autoConsent = pm.getBoolean("pref_autoconsent", true)
            g_userDisconnect = false
            if (g_autoConnect == false) {
                if (g_retryTimer != null) {
                    stopRetryTimer()
                    mainFragment?.refreshInfo()
                }
            } else {
                if ((meshAgent == null) && (!g_userDisconnect) && (g_retryTimer == null)) {
                    toggleAgentConnection(false)
                }
            }
            if (g_autoConsent) {
                startProjection()
            }
            // Do NOT stop service when autoConsent is off — service lifecycle is
            // controlled by user disconnect only, not by settings reload
        }
    }

    // Start the connection retry timer, try to connect the agent every 10 seconds
    private fun startRetryTimer() {
        this.runOnUiThread {
            if (g_retryTimer == null) {
                g_retryTimer = object : CountDownTimer(120000000, 10000) {
                    override fun onTick(millisUntilFinished: Long) {
                        println("onTick!!!")
                        // Poll MDM for link change every tick (fallback when broadcast is not delivered)
                        if (hardCodedServerLink == null) {
                            val mdmLink = getMdmServerLink()
                            if (mdmLink != null && mdmLink != serverLink) {
                                setMeshServerLink(mdmLink)
                                return
                            }
                        }
                        if ((meshAgent == null) && (!g_userDisconnect)) {
                            toggleAgentConnection(false)
                        }
                    }

                    override fun onFinish() {
                        println("onFinish!!!")
                        stopRetryTimer()
                        startRetryTimer()
                    }
                }
                g_retryTimer?.start()
            }
        }
    }

    // Stop the connection retry timer
    private fun stopRetryTimer() {
        this.runOnUiThread {
            if (g_retryTimer != null) {
                g_retryTimer?.cancel()
                g_retryTimer = null
            }
        }
    }

    private fun getMdmServerLink(): String? {
        return try {
            val rm = getSystemService(Context.RESTRICTIONS_SERVICE) as RestrictionsManager
            val bundle = rm.applicationRestrictions
            val link = bundle?.getString("link_setup_server")
            if (!link.isNullOrEmpty()) link else null
        } catch (e: Exception) {
            null
        }
    }

    private val mdmConfigReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_APPLICATION_RESTRICTIONS_CHANGED) {
                val mdmLink = getMdmServerLink()
                if (mdmLink != null && mdmLink != serverLink && hardCodedServerLink == null) {
                    setMeshServerLink(mdmLink)
                }
            }
        }
    }

    companion object {
        private const val REQUEST_CODE = 100
        const val REQUEST_ALL_PERMISSIONS = 1
    }
}