package com.parampilot.auto

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

/** One session per car connection. Attaches to the shared singleton CommaClient for the session lifetime. */
class ParamAutoSession : Session() {
    private var client: CommaClient? = null
    private var navScreen: NavScreen? = null
    private var locationManager: LocationManager? = null

    private val feederListener = LocationListener { loc -> PhoneGpsFeeder.onLocation(loc) }

    /** True after the host backgrounded this session; the next
     *  resume is a reopen, not the initial create. */
    private var wasBackgrounded = false

    /** onCreateScreen may repeat for one session; count once. */
    private var countedCarSession = false
    private var isForeground = false

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                if (!isForeground) {
                    isForeground = true
                    NavStateManager.carAppForegroundChanged(true)
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                wasBackgrounded = true
                if (isForeground) {
                    isForeground = false
                    NavStateManager.carAppForegroundChanged(false)
                }
            }

            override fun onResume(owner: LifecycleOwner) {
                // Reopen while navigation is running must land on
                // navigation, not a Search/Routes screen left on
                // the stack (Param, 2026-12-12). Observed here, on
                // the Session: when Search is top, NavScreen is
                // stopped and its onResume never runs (review
                // HIGH). Only on return from background, so an
                // intentional in-session Search push is untouched.
                if (!wasBackgrounded) return
                wasBackgrounded = false
                if (NavStateManager.activeDestination == null) return
                try {
                    val sm = navScreen?.screenManager ?: return
                    if (sm.top !is NavScreen) {
                        sm.popToRoot()
                        ConnectionJournal.record(
                            ConnectionJournal.CAT_NAV,
                            "AA reopen: popped to navigation"
                        )
                    }
                } catch (_: Exception) {
                }
            }

            override fun onDestroy(owner: LifecycleOwner) {
                if (isForeground) {
                    isForeground = false
                    NavStateManager.carAppForegroundChanged(false)
                }
                NavigationNotification.cancel(carContext)
                if (countedCarSession) {
                    countedCarSession = false
                    NavStateManager.carSessionEnded()
                }
                stopFeederLocation()
                client?.detach()
                client = null
                navScreen = null
            }
        })
    }

    override fun onCreateScreen(intent: Intent): Screen {
        if (!countedCarSession) {
            countedCarSession = true
            NavStateManager.carSessionStarted()
        }
        // Repeat onCreateScreen must not attach again: detach
        // runs once on destroy (review r1 leak).
        val c = client ?: CommaClient.getInstance(carContext)
            .attach().also { client = it }
        val mode = c.getConnectionMode()
        if (mode == CommaClient.MODE_AUTO || mode == CommaClient.MODE_BLUETOOTH) {
            BleBridgeClient.startIfPaired(carContext)
        }
        startFeederLocation()
        val screen = NavScreen(carContext, c)
        navScreen = screen
        // NF-6: a session can be created BY a navigation request
        // (Assistant / another app) — the intent carries it.
        screen.handleNavigationIntent(intent)
        return screen
    }

    /**
     * NF-6: navigation requests that arrive while the session is
     * already running (the Assistant's "navigate to …" while
     * ParamAuto is the default navigation app) are handed to the
     * nav screen, which sends a coordinate destination on or
     * opens the search already run for a place query.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        navScreen?.handleNavigationIntent(intent)
    }

    override fun onCarConfigurationChanged(newConfiguration: Configuration) {
        super.onCarConfigurationChanged(newConfiguration)
        val nav = navScreen
        nav?.onCarConfigurationChanged()
        try {
            val top = nav?.screenManager?.top
            if (top != null && top !== nav) {
                top.invalidate()
                ConnectionJournal.record(
                    ConnectionJournal.CAT_NAV,
                    "AA config changed: invalidated ${top.javaClass.simpleName}"
                )
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Supplies phone GPS fixes to [PhoneGpsFeeder] for the life of the
     * car session, so a trip started from Android Auto keeps feeding
     * the comma even when the phone activity is not running. Registered
     * only when the "Phone location → Comma" toggle is on AND location
     * permission was already granted through that toggle's in-app gate;
     * never requested here. Fixes are ignored unless a feeding session
     * is active.
     */
    private fun startFeederLocation() {
        if (!NavStateManager.usePhoneLocationToComma) return
        if (ContextCompat.checkSelfPermission(carContext, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        try {
            val lm = carContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
            locationManager = lm
            lm.requestLocationUpdates(
                LocationManager.GPS_PROVIDER, 1000L, 0f, feederListener, Looper.getMainLooper()
            )
        } catch (_: Exception) {
            // No GPS provider or the permission raced away: the AA side
            // simply has no fix source; the phone activity still feeds.
        }
    }

    private fun stopFeederLocation() {
        try {
            locationManager?.removeUpdates(feederListener)
        } catch (e: Exception) { android.util.Log.w("ParamAuto", "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        locationManager = null
    }
}
